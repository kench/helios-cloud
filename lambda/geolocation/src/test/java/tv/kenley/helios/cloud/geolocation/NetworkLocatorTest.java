package tv.kenley.helios.cloud.geolocation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.smithy.model.node.Node;
import tv.kenley.helios.cloud.common.DeviceLookup;
import tv.kenley.helios.cloud.events.model.NetworkScanInput;

class NetworkLocatorTest {
  static final String DEVICE = "d-01JD5VY2K7M9Q4R6T8V0X2Z4B6";
  static final Instant NOW = Instant.ofEpochMilli(GpsVectors.RECEIVED_AT).plusSeconds(1);

  /** A made-up position, never a real device's. */
  static final Geolocator.Found FOUND = new Geolocator.Found(-33.5, 151.25, 42.5);

  final DeviceLookup devices = mock(DeviceLookup.class);
  final DynamoDbClient db = mock(DynamoDbClient.class);
  final List<String> log = new ArrayList<>();
  final List<NetworkScanInput> asked = new ArrayList<>();
  Geolocator.Answer answer = FOUND;
  Map<String, AttributeValue> latest = null;

  final Geolocator provider =
      new Geolocator() {
        @Override
        public String name() {
          return "beacondb";
        }

        @Override
        public Answer locate(NetworkScanInput scan) {
          asked.add(scan);
          return answer;
        }
      };

  final NetworkLocator locator =
      new NetworkLocator(
          devices, db, "Locations", provider, Clock.fixed(NOW, ZoneOffset.UTC), log::add);

  @BeforeEach
  void setUp() {
    when(devices.deviceId(GpsVectors.THING)).thenReturn(Optional.of(DEVICE));
    when(db.getItem(any(GetItemRequest.class)))
        .thenAnswer(call -> GetItemResponse.builder().item(latest).build());
  }

  static String scan() {
    return GpsVectors.body(GpsVectors.named("wifi and bluetooth"));
  }

  List<Map<String, AttributeValue>> puts(int count) {
    ArgumentCaptor<PutItemRequest> put = ArgumentCaptor.forClass(PutItemRequest.class);
    verify(db, times(count)).putItem(put.capture());
    put.getAllValues().forEach(p -> assertEquals("Locations", p.tableName()));
    return put.getAllValues().stream().map(PutItemRequest::item).toList();
  }

  /** The last lookup, as the locator stores it, {@code ago} before now. */
  void lookedUp(Duration ago, String digest, boolean found) {
    latest = new HashMap<>();
    latest.put("result", AttributeValue.fromS(found ? "found" : "not_found"));
    latest.put("scan_digest", AttributeValue.fromS(digest));
    latest.put("looked_up_at", AttributeValue.fromS(NOW.minus(ago).toString()));
    if (found) {
      latest.put("latitude", AttributeValue.fromN("-33.5"));
      latest.put("longitude", AttributeValue.fromN("151.25"));
      latest.put("horizontal_error_m", AttributeValue.fromN("42.5"));
    }
  }

  String digestOfScan() {
    return NetworkLocator.digest(ScanEvent.parse(scan()).scan());
  }

  @Test
  void storesFoundPositionsAndTheLookup() {
    assertEquals(NetworkLocator.Result.FOUND, locator.handle("m-1", scan()));

    assertEquals(1, asked.size());
    List<Map<String, AttributeValue>> items = puts(2);
    Map<String, AttributeValue> row = items.get(0);
    assertEquals("DEVICE#" + DEVICE, row.get("pk").s());
    assertEquals("T#2027-01-01T20:00:04.800Z", row.get("sk").s());
    assertEquals("network", row.get("source").s());
    assertEquals("2d", row.get("mode").s());
    assertEquals("2027-01-01T20:00:04.800Z", row.get("time").s());
    assertEquals("-33.5", row.get("latitude").n());
    assertEquals("151.25", row.get("longitude").n());
    assertEquals("42.5", row.get("horizontal_error_m").n());
    assertEquals("beacondb", row.get("provider").s());
    assertEquals("2027-01-01T20:00:04.800Z", row.get("received_at").s());
    assertEquals(
        Long.toString(
            Instant.ofEpochMilli(GpsVectors.RECEIVED_AT)
                .plus(Duration.ofDays(30))
                .getEpochSecond()),
        row.get("expires_at").n(),
        "30 days from when AWS IoT received it");
    assertEquals(DEVICE, row.get("device_id").s());

    Map<String, AttributeValue> last = items.get(1);
    assertEquals("NETWORK#LATEST", last.get("sk").s());
    assertEquals("found", last.get("result").s());
    assertEquals("-33.5", last.get("latitude").n());
    assertEquals("4", last.get("wifi_access_points").n());
    assertEquals("2", last.get("bluetooth_beacons").n());
    assertEquals(digestOfScan(), last.get("scan_digest").s());
    assertEquals(NOW.toString(), last.get("looked_up_at").s());
    assertEquals("2027-01-01T20:00:04.800Z", last.get("scanned_at").s());

    String line = log.getFirst();
    assertTrue(line.contains("\"result\":\"found\""), line);
    assertTrue(line.contains("\"lookup\":\"asked\""), line);
    assertFalse(line.contains("00:00:5e") || line.contains("33.5"), "no address or position");
  }

  @Test
  void storesOnlyTheLookupWhenNotFound() {
    answer = new Geolocator.NotFound("BeaconDB knows none of them");

    assertEquals(NetworkLocator.Result.NOT_FOUND, locator.handle("m-1", scan()));

    Map<String, AttributeValue> last = puts(1).getFirst();
    assertEquals("NETWORK#LATEST", last.get("sk").s());
    assertEquals("not_found", last.get("result").s());
    assertFalse(last.containsKey("latitude"));
    assertTrue(log.getFirst().contains("knows none"), log.getFirst());
  }

  @Test
  void reusesTheAnswerForTheSameScan() {
    lookedUp(Duration.ofMinutes(14), digestOfScan(), true);

    assertEquals(NetworkLocator.Result.FOUND, locator.handle("m-1", scan()));

    assertEquals(List.of(), asked, "BeaconDB isn't asked again");
    List<Map<String, AttributeValue>> items = puts(2);
    assertEquals("-33.5", items.get(0).get("latitude").n());
    assertEquals(
        NOW.minus(Duration.ofMinutes(14)).toString(), items.get(1).get("looked_up_at").s());
    assertTrue(log.getFirst().contains("\"lookup\":\"reused\""), log.getFirst());
  }

  @Test
  void asksAgainAfterFifteenMinutes() {
    lookedUp(Duration.ofMinutes(15), digestOfScan(), true);

    locator.handle("m-1", scan());

    assertEquals(1, asked.size());
  }

  @Test
  void reusesNotFoundAnswers() {
    lookedUp(Duration.ofMinutes(5), digestOfScan(), false);

    assertEquals(NetworkLocator.Result.NOT_FOUND, locator.handle("m-1", scan()));

    assertEquals(List.of(), asked);
  }

  @Test
  void dropsOtherScansWithinMinutes() {
    lookedUp(Duration.ofSeconds(30), "another", true);

    assertEquals(NetworkLocator.Result.DROPPED, locator.handle("m-1", scan()));

    assertEquals(List.of(), asked);
    verify(db, never()).putItem(any(PutItemRequest.class));
  }

  @Test
  void asksForOtherScansAfterMinutes() {
    lookedUp(Duration.ofSeconds(61), "another", true);

    locator.handle("m-1", scan());

    assertEquals(1, asked.size());
  }

  @Test
  void doesntAskAboutAnEmptyScan() {
    String empty =
        GpsVectors.scan(
            p -> p.withMember("wifi", Node.arrayNode()).withMember("bluetooth", Node.arrayNode()));

    assertEquals(NetworkLocator.Result.NOT_FOUND, locator.handle("m-1", empty));

    assertEquals(List.of(), asked);
    assertEquals("0", puts(1).getFirst().get("wifi_access_points").n());
  }

  @Test
  void keysScansWithUnsortableTimesByArrival() {
    String future = GpsVectors.scan(p -> p.withMember("scanned_at", "+10000-01-01T00:00:00Z"));
    // The model's timestamp parser may refuse such a year; either way nothing throws.
    NetworkLocator.Result result = locator.handle("m-1", future);
    if (result == NetworkLocator.Result.FOUND) {
      assertEquals(
          "T#"
              + Instant.ofEpochMilli(GpsVectors.RECEIVED_AT)
                  .toString()
                  .replace("Z", "")
                  .substring(0, 19)
              + ".300Z",
          puts(2).get(0).get("sk").s());
    } else {
      assertEquals(NetworkLocator.Result.DROPPED, result);
    }
  }

  @Test
  void dropsInvalidScansAndUnknownThings() {
    assertEquals(NetworkLocator.Result.DROPPED, locator.handle("m-1", "{}"));
    when(devices.deviceId(GpsVectors.THING)).thenReturn(Optional.empty());
    assertEquals(NetworkLocator.Result.DROPPED, locator.handle("m-2", scan()));

    assertEquals(List.of(), asked);
    verify(db, never()).putItem(any(PutItemRequest.class));
    assertTrue(log.get(1).contains("not a registered device"), log.get(1));
    assertFalse(log.get(1).contains("00:00:5e"), log.get(1));
  }

  @Test
  void throwsWhenTheProviderCantAnswerSoSqsRetries() {
    Geolocator down =
        new Geolocator() {
          @Override
          public String name() {
            return "beacondb";
          }

          @Override
          public Answer locate(NetworkScanInput scan) {
            throw new UnavailableException("BeaconDB answered 503", null);
          }
        };
    NetworkLocator failing =
        new NetworkLocator(
            devices, db, "Locations", down, Clock.fixed(NOW, ZoneOffset.UTC), log::add);

    assertThrows(Geolocator.UnavailableException.class, () -> failing.handle("m-1", scan()));
    verify(db, never()).putItem(any(PutItemRequest.class));
  }

  @Test
  void digestsTheSetOfAddresses() {
    NetworkScanInput scan = ScanEvent.parse(scan()).scan();
    NetworkScanInput fewer =
        ScanEvent.parse(GpsVectors.scan(p -> p.withMember("bluetooth", Node.arrayNode()))).scan();

    assertEquals(64, NetworkLocator.digest(scan).length());
    assertEquals(NetworkLocator.digest(scan), NetworkLocator.digest(scan));
    assertNotEquals(NetworkLocator.digest(scan), NetworkLocator.digest(fewer));
  }
}
