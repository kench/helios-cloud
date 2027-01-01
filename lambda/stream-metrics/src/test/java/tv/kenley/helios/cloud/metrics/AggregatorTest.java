package tv.kenley.helios.cloud.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.smithy.model.node.ObjectNode;
import tv.kenley.helios.cloud.common.DeviceLookup;
import tv.kenley.helios.cloud.common.SessionRecord;
import tv.kenley.helios.cloud.common.StreamMetricsTable;

/** The aggregator end to end, against an in-memory table. */
class AggregatorTest {
  static final String DEVICE = "d-01JD5VY2K7M9Q4R6T8V0X2Z4B6";
  static final Instant NOW = Instant.parse("2026-12-28T20:01:00Z");

  final FakeTable table = new FakeTable();
  final DeviceLookup devices = mock(DeviceLookup.class);
  final List<String> logged = new ArrayList<>();
  final Aggregator aggregator =
      new Aggregator(
          devices,
          new MetricsStore(table, "StreamMetrics"),
          logged::add,
          Clock.fixed(NOW, ZoneOffset.UTC));

  AggregatorTest() {
    when(devices.deviceId(anyString())).thenReturn(Optional.empty());
    when(devices.deviceId(Vectors.THING)).thenReturn(Optional.of(DEVICE));
  }

  static Stream<Arguments> eachCase() {
    return Vectors.cases().stream()
        .map(c -> Arguments.of(c.expectStringMember("name").getValue(), c));
  }

  SessionRecord session() {
    Map<String, AttributeValue> item =
        table.items.get(
            StreamMetricsTable.sessionsKey(DEVICE, "pocket")
                + "|"
                + StreamMetricsTable.sessionSortKey(Vectors.SESSION));
    return item == null ? null : SessionRecord.fromItem(item);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("eachCase")
  void storesValidCasesAndDropsInvalidOnes(String name, ObjectNode vector) {
    boolean valid = vector.expectBooleanMember("valid").getValue();

    Aggregator.Result result = aggregator.handle("m-1", Vectors.body(vector));

    assertEquals(valid ? Aggregator.Result.STORED : Aggregator.Result.DROPPED, result);
    assertEquals(valid ? 2 : 0, table.items.size());
    assertEquals(1, logged.size());
    assertEquals(valid, logged.getFirst().contains("\"result\":\"stored\""), logged.getFirst());
    // No CloudWatch metrics (owner, 2026-12-28): log lines only, never EMF.
    assertTrue(logged.stream().noneMatch(line -> line.contains("_aws")), logged.toString());
  }

  @Test
  void storesTheWindowItem() {
    aggregator.handle("m-1", Vectors.window(42));

    Map<String, AttributeValue> window =
        table.items.get("SESSION#" + Vectors.SESSION + "|W#0000000000000000042");
    assertEquals(DEVICE, window.get("device_id").s());
    assertEquals("pocket", window.get("stream_id").s());
    assertEquals("42", window.get("seq").n());
    assertEquals("2026-12-28T20:07:00Z", window.get("start").s());
    assertEquals("2026-12-28T20:00:10.200Z", window.get("received_at").s());
    assertTrue(window.get("payload").s().startsWith("{\"stream_id\":\"pocket\""));
    assertEquals(
        Instant.parse("2027-01-11T20:07:00Z").getEpochSecond(),
        Long.parseLong(window.get("expires_at").n()));
  }

  @Test
  void countsDuplicatesOnce() {
    assertEquals(Aggregator.Result.STORED, aggregator.handle("m-1", Vectors.window(0)));
    assertEquals(Aggregator.Result.DUPLICATE, aggregator.handle("m-2", Vectors.window(0)));

    SessionRecord session = session();
    assertEquals(1, session.windowsReceived());
    assertEquals(6, session.totalNaks());
    assertEquals(1, session.version());
    assertTrue(logged.get(1).contains("\"result\":\"duplicate\""), logged.get(1));
    assertEquals(1, logged.stream().filter(line -> line.contains("\"result\":\"stored\"")).count());
  }

  @Test
  void addsWindowsOutOfOrderAndCountsGaps() {
    aggregator.handle("m-1", Vectors.window(3));
    aggregator.handle("m-2", Vectors.window(0));
    aggregator.handle("m-3", Vectors.window(1));

    SessionRecord session = session();
    assertEquals(3, session.windowsReceived());
    // Window 2 hasn't come.
    assertEquals(1, session.windowsMissing());
    assertEquals(3, session.lastSeq());
    assertEquals(Instant.parse("2026-12-28T20:00:00Z"), session.startedAt());
    assertEquals(Instant.parse("2026-12-28T20:00:40Z"), session.lastWindowAt());
    assertEquals(30_000, session.liveMs());
    assertNull(session.endedAt());

    // The late window fills the gap.
    aggregator.handle("m-4", Vectors.window(2));
    assertEquals(0, session().windowsMissing());
    assertEquals(4, session().windowsReceived());
  }

  @Test
  void keepsTheLatestStateWhenLateWindowsCome() {
    aggregator.handle(
        "m-1",
        Vectors.window(p ->
            p.withMember("seq", 5)
                .withMember(
                    "output", p.expectObjectMember("output").withMember("state", "degraded"))));
    aggregator.handle("m-2", Vectors.window(1));

    SessionRecord session = session();
    assertEquals("degraded", session.state());
    assertEquals(5, session.lastSeq());
    assertEquals(Map.of("degraded", 10_000L, "up", 10_000L), session.stateMs());
  }

  @Test
  void recordsTheFinalWindow() {
    aggregator.handle("m-1", Vectors.window(0));
    aggregator.handle("m-2", Vectors.body(Vectors.named("final window when the stream stops")));

    SessionRecord session = session();
    assertEquals(Instant.parse("2026-12-28T20:00:04.300Z"), session.endedAt());
    assertEquals("down", session.state());
    assertEquals(42, session.windowsMissing());
    // Active links went to 0 below the 2 the output has.
    assertEquals(4_300, session.degradedLinkMs());
  }

  @Test
  void summarizesLinks() {
    aggregator.handle("m-1", Vectors.window(0));
    aggregator.handle("m-2", Vectors.window(1));

    SessionRecord session = session();
    SessionRecord.Link wlan = session.links().get("wlan0");
    assertEquals("wifi", wlan.kind());
    assertEquals(20, wlan.connectedS());
    assertEquals(6, wlan.naks());
    assertEquals(7_620_000, wlan.txBytes());
    assertEquals(45.2, wlan.rttSum() / wlan.rttSamples(), 1e-9);
    assertEquals(120.0, wlan.rttMax());
    assertEquals(120.0, session.maxLinkRttMs());
    assertEquals(6010.0, session.bitrateSum() / session.bitrateSamples(), 1e-9);
    assertEquals(6400.0, session.bitrateMax());
    assertEquals(12, session.totalNaks());
  }

  @Test
  void dropsWindowsOlderThanTheyAreKept() {
    Aggregator old =
        new Aggregator(
            devices,
            new MetricsStore(table, "StreamMetrics"),
            logged::add,
            Clock.fixed(Instant.parse("2027-01-12T00:00:00Z"), ZoneOffset.UTC));

    assertEquals(Aggregator.Result.DROPPED, old.handle("m-1", Vectors.window(0)));
    assertTrue(table.items.isEmpty());
    assertTrue(logged.getFirst().contains("older than 14 days"), logged.getFirst());
  }

  @Test
  void dropsWindowsFromThingsThatAreNotDevices() {
    when(devices.deviceId(Vectors.THING)).thenReturn(Optional.empty());

    assertEquals(Aggregator.Result.DROPPED, aggregator.handle("m-1", Vectors.window(0)));
    assertTrue(table.items.isEmpty());
    assertTrue(logged.getFirst().contains("not a registered device"), logged.getFirst());
  }

  @Test
  void addsWindowsWithoutFigures() {
    aggregator.handle("m-1", Vectors.body(Vectors.named("no samples: every uplink gone")));

    SessionRecord session = session();
    assertEquals(1, session.windowsReceived());
    assertNull(session.bitrateMax());
    assertNull(session.maxLinkRttMs());
    assertEquals(0, session.bitrateSamples());
    assertEquals(Map.of("no_uplinks", 10_000L), session.stateMs());
    assertTrue(session.links().isEmpty());
    assertEquals(10_000, session.degradedLinkMs());
  }
}
