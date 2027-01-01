package tv.kenley.helios.cloud.geolocation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;

class ScanEventTest {
  static Stream<ObjectNode> deliveredCases() {
    // The rule only takes helios/+/evt/gps: a case on another topic never reaches the Lambda.
    return GpsVectors.cases().stream()
        .filter(c -> c.expectStringMember("topic").getValue().endsWith("/evt/gps"));
  }

  @ParameterizedTest
  @MethodSource("deliveredCases")
  void agreesWithTheContractsVectors(ObjectNode vector) {
    boolean valid = vector.expectBooleanMember("valid").getValue();
    String body = GpsVectors.body(vector);
    String name = vector.expectStringMember("name").getValue();
    if (valid) {
      ScanEvent.parse(body);
    } else {
      assertThrows(ScanEvent.InvalidScanException.class, () -> ScanEvent.parse(body), name);
    }
  }

  @Test
  void readsTheScan() {
    ScanEvent event = ScanEvent.parse(GpsVectors.body(GpsVectors.named("wifi and bluetooth")));

    assertEquals(GpsVectors.THING, event.thing());
    assertEquals(Instant.ofEpochMilli(GpsVectors.RECEIVED_AT), event.receivedAt());
    assertEquals(Instant.parse("2027-01-01T20:00:04.800Z"), event.scan().getScannedAt());
    assertEquals(4, event.scan().getWifi().size());
    assertEquals("00:00:5e:00:53:01", event.scan().getWifi().getFirst().getBssid());
    assertEquals(-51, event.scan().getWifi().getFirst().getSignalDbm());
    assertEquals(2, event.scan().getBluetooth().size());
  }

  @Test
  void refusesNamedBluetoothBeacons() {
    String body =
        GpsVectors.scan(p ->
            p.withMember(
                "bluetooth",
                Node.arrayNode(
                    Node.objectNodeBuilder()
                        .withMember("address", "00:00:5e:00:53:a1")
                        .withMember("signal_dbm", -60)
                        .withMember("name", "Kitchen speaker")
                        .build())));
    assertThrows(ScanEvent.InvalidScanException.class, () -> ScanEvent.parse(body));
  }

  @Test
  void refusesTwentyOneBeacons() {
    String body =
        GpsVectors.scan(p -> {
          java.util.List<Node> beacons = new java.util.ArrayList<>();
          for (int i = 0; i < 21; i++) {
            beacons.add(
                Node.objectNodeBuilder()
                    .withMember("address", String.format("00:00:5e:00:56:%02x", i))
                    .withMember("signal_dbm", -40 - i)
                    .build());
          }
          return p.withMember("bluetooth", Node.fromNodes(beacons));
        });
    assertThrows(ScanEvent.InvalidScanException.class, () -> ScanEvent.parse(body));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "[]",
        "not json",
        "{\"topic_thing\":\"t-1\"}",
        "{\"received_at\":1}",
      })
  void dropsMessagesThatArentFromTheRule(String body) {
    assertThrows(ScanEvent.InvalidScanException.class, () -> ScanEvent.parse(body));
  }

  @Test
  void refusesAnotherThingsMessage() {
    ObjectNode vector = GpsVectors.named("wifi and bluetooth");
    String body =
        Node.printJson(
            vector
                .expectObjectMember("message")
                .withMember("topic_thing", "t-someone-else")
                .withMember("received_at", Node.from(GpsVectors.RECEIVED_AT)));
    ScanEvent.InvalidScanException e =
        assertThrows(ScanEvent.InvalidScanException.class, () -> ScanEvent.parse(body));
    assertTrue(e.getMessage().contains("topic"), e.getMessage());
  }
}
