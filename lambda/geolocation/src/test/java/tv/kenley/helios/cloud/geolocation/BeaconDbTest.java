package tv.kenley.helios.cloud.geolocation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;
import tv.kenley.helios.cloud.events.model.NetworkScanInput;

class BeaconDbTest {
  static final URI ENDPOINT = URI.create("https://geolocate.example/v1/geolocate");

  final List<String> sent = new ArrayList<>();

  static NetworkScanInput scan() {
    return ScanEvent.parse(GpsVectors.body(GpsVectors.named("wifi and bluetooth"))).scan();
  }

  BeaconDb answering(int status, String body) {
    return new BeaconDb(
        ENDPOINT,
        (uri, request) -> {
          assertEquals(ENDPOINT, uri);
          sent.add(request);
          return new BeaconDb.Reply(status, body);
        });
  }

  @Test
  void asksWithEveryFallbackOff() {
    answering(404, "{}").locate(scan());

    ObjectNode request = Node.parse(sent.getFirst()).expectObjectNode();
    assertEquals(false, request.expectBooleanMember("considerIp").getValue());
    ObjectNode fallbacks = request.expectObjectMember("fallbacks");
    assertEquals(false, fallbacks.expectBooleanMember("ipf").getValue());
    assertEquals(false, fallbacks.expectBooleanMember("lacf").getValue());
    ObjectNode first =
        request.expectArrayMember("wifiAccessPoints").get(0).orElseThrow().expectObjectNode();
    assertEquals("00:00:5e:00:53:01", first.expectStringMember("macAddress").getValue());
    assertEquals(-51, first.expectNumberMember("signalStrength").getValue().intValue());
    assertEquals(2437, first.expectNumberMember("frequency").getValue().intValue());
    assertEquals(6, first.expectNumberMember("channel").getValue().intValue());
    assertEquals(4, request.expectArrayMember("wifiAccessPoints").size());
    assertEquals(2, request.expectArrayMember("bluetoothBeacons").size());
    assertTrue(!sent.getFirst().contains("ssid"), "never a network name");
  }

  @Test
  void readsPositions() {
    Geolocator.Answer answer =
        answering(200, "{\"location\":{\"lat\":-33.5,\"lng\":151.25},\"accuracy\":42.5}")
            .locate(scan());

    assertEquals(new Geolocator.Found(-33.5, 151.25, 42.5), answer);
  }

  @ParameterizedTest
  @ValueSource(ints = {404, 400})
  void notFoundIsAnAnswer(int status) {
    assertInstanceOf(Geolocator.NotFound.class, answering(status, "{}").locate(scan()));
  }

  @ParameterizedTest
  @ValueSource(ints = {429, 500, 502, 503})
  void retriesWhenBeaconDbCantAnswer(int status) {
    assertThrows(Geolocator.UnavailableException.class, () -> answering(status, "").locate(scan()));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "not json",
        "{}",
        "{\"location\":{\"lat\":\"x\",\"lng\":2},\"accuracy\":1}",
        "{\"location\":{\"lat\":91,\"lng\":2},\"accuracy\":1}",
        "{\"location\":{\"lat\":1,\"lng\":2},\"accuracy\":-1}",
      })
  void retriesPositionsItCantRead(String body) {
    assertThrows(Geolocator.UnavailableException.class, () -> answering(200, body).locate(scan()));
  }

  @Test
  void retriesNetworkFailures() {
    BeaconDb failing =
        new BeaconDb(
            ENDPOINT,
            (uri, body) -> {
              throw new IOException("connection reset");
            });
    assertThrows(Geolocator.UnavailableException.class, () -> failing.locate(scan()));
  }

  @Test
  void anInterruptIsRetried() {
    BeaconDb interrupted =
        new BeaconDb(
            ENDPOINT,
            (uri, body) -> {
              throw new InterruptedException();
            });
    assertThrows(Geolocator.UnavailableException.class, () -> interrupted.locate(scan()));
    assertTrue(Thread.interrupted(), "the interrupt is kept");
  }

  @Test
  void namesItself() {
    assertEquals("beacondb", BeaconDb.over(BeaconDb.ENDPOINT).name());
    assertTrue(BeaconDb.USER_AGENT.startsWith("helios-cloud"));
  }
}
