package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.smithy.java.framework.model.ValidationException;
import tv.kenley.helios.cloud.common.SessionRecord;
import tv.kenley.helios.cloud.common.StreamMetricsTable;
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.DeviceRole;
import tv.kenley.helios.cloud.control.model.DeviceStatus;
import tv.kenley.helios.cloud.control.model.DeviceSummary;
import tv.kenley.helios.cloud.control.model.GetStreamMetricsInput;
import tv.kenley.helios.cloud.control.model.GetStreamMetricsOutput;
import tv.kenley.helios.cloud.control.model.ListStreamSessionsInput;
import tv.kenley.helios.cloud.control.model.ListStreamSessionsOutput;
import tv.kenley.helios.cloud.control.model.MetricsOutputState;
import tv.kenley.helios.cloud.control.model.MetricsStep;
import tv.kenley.helios.cloud.control.model.MetricsTransport;
import tv.kenley.helios.cloud.control.model.MetricsWindowEntry;
import tv.kenley.helios.cloud.control.model.StreamSession;
import tv.kenley.helios.cloud.control.model.StreamSessionNotFound;
import tv.kenley.helios.cloud.control.model.WindowLink;

class StreamMetricsReaderTest {
  static final String ID = DeviceDirectoryTest.ID;
  static final String OLD = "01JDA0000000000000000000S0";
  static final String SESSION = "01JDA0000000000000000000S1";
  static final Instant START = Instant.parse("2026-12-28T20:00:00Z");

  /**
   * An in-memory table for the reader's calls: GetItem, and Query with its key conditions, filter,
   * order, limit (before the filter, as DynamoDB) and paging.
   */
  static final class FakeTable implements DynamoDbClient {
    final NavigableMap<String, Map<String, AttributeValue>> items = new TreeMap<>();
    final List<QueryRequest> queries = new ArrayList<>();

    void put(Map<String, AttributeValue> item) {
      items.put(item.get("pk").s() + "|" + item.get("sk").s(), item);
    }

    @Override
    public GetItemResponse getItem(GetItemRequest request) {
      return GetItemResponse.builder()
          .item(items.get(request.key().get("pk").s() + "|" + request.key().get("sk").s()))
          .build();
    }

    @Override
    public QueryResponse query(QueryRequest request) {
      queries.add(request);
      Map<String, AttributeValue> values = request.expressionAttributeValues();
      String pk = values.get(":pk").s();
      List<Map<String, AttributeValue>> matching = new ArrayList<>();
      for (Map<String, AttributeValue> item : items.values()) {
        if (!item.get("pk").s().equals(pk)) {
          continue;
        }
        String sk = item.get("sk").s();
        boolean key =
            switch (request.keyConditionExpression()) {
              case "pk = :pk AND begins_with(sk, :session)" ->
                  sk.startsWith(values.get(":session").s());
              case "pk = :pk AND begins_with(sk, :w)" -> sk.startsWith(values.get(":w").s());
              case "pk = :pk AND sk > :after" -> sk.compareTo(values.get(":after").s()) > 0;
              default -> throw new IllegalArgumentException(request.keyConditionExpression());
            };
        if (key) {
          matching.add(item);
        }
      }
      if (Boolean.FALSE.equals(request.scanIndexForward())) {
        java.util.Collections.reverse(matching);
      }
      if (request.hasExclusiveStartKey()) {
        String after = request.exclusiveStartKey().get("sk").s();
        boolean forward = !Boolean.FALSE.equals(request.scanIndexForward());
        matching.removeIf(item ->
            forward
                ? item.get("sk").s().compareTo(after) <= 0
                : item.get("sk").s().compareTo(after) >= 0);
      }
      int limit = request.limit() == null ? Integer.MAX_VALUE : request.limit();
      List<Map<String, AttributeValue>> scanned =
          matching.subList(0, Math.min(limit, matching.size()));
      List<Map<String, AttributeValue>> returned = new ArrayList<>();
      for (Map<String, AttributeValue> item : scanned) {
        if (request.filterExpression() == null
            || (item.get("device_id").equals(values.get(":device"))
                && item.get("stream_id").equals(values.get(":stream")))) {
          returned.add(item);
        }
      }
      QueryResponse.Builder response =
          QueryResponse.builder().items(returned).scannedCount(scanned.size());
      if (scanned.size() < matching.size()) {
        Map<String, AttributeValue> last = scanned.getLast();
        response.lastEvaluatedKey(Map.of("pk", last.get("pk"), "sk", last.get("sk")));
      }
      return response.build();
    }

    @Override
    public String serviceName() {
      return "dynamodb";
    }

    @Override
    public void close() {}
  }

  final FakeTable table = new FakeTable();
  final DeviceDirectory devices = mock(DeviceDirectory.class);
  final StreamMetricsReader reader =
      new StreamMetricsReader(
          devices,
          table,
          "StreamMetrics",
          Clock.fixed(Instant.parse("2026-12-29T00:00:00Z"), ZoneOffset.UTC));

  static SessionRecord session(String id, Instant endedAt) {
    return new SessionRecord(
        ID,
        "pocket",
        id,
        "kenley",
        "srtla",
        "up",
        START,
        START.plusSeconds(60),
        endedAt,
        6,
        6,
        60_000,
        6010.0 * 60,
        60,
        6400.0,
        2,
        120.0,
        18,
        10_000,
        Map.of("up", 50_000L, "degraded", 10_000L),
        Map.of(
            "wlan0",
            new SessionRecord.Link(
                "wifi", 60, 2, 45.0 * 60, 60, 120.0, 3000.0 * 60, 60, 3600.0, 18, 22_860_000),
            "eth0",
            new SessionRecord.Link("ethernet", 60, 0, 0, 0, null, 0, 0, null, 0, 0)),
        7);
  }

  /** A window's payload as the stream-metrics Lambda stores it. */
  static String payload(long seq, String state, double bitrateAvg, int samples, String linkName) {
    return String.join(
            "",
            "{\"stream_id\":\"pocket\",\"session_id\":\"%s\",\"seq\":%d,",
            "\"window\":{\"start\":\"%s\",\"duration_ms\":10000,\"samples\":%d},",
            "\"final\":false,",
            "\"encoder\":{\"kind\":\"ffmpeg\",",
            "\"fps\":{\"min\":29.0,\"avg\":30.0,\"max\":30.0},",
            "\"bitrate_kbps\":{\"min\":%s,\"avg\":%s,\"max\":%s},",
            "\"drop_frames\":1,\"dup_frames\":0},",
            "\"source_kbps\":{\"min\":2900.0,\"avg\":3000.0,\"max\":3100.0},",
            "\"output\":{\"id\":\"kenley\",\"transport\":\"srtla\",\"state\":\"%s\",",
            "\"negotiated_latency_ms\":2000,\"active_links\":{\"min\":1,\"max\":2},",
            "\"total_links\":2,\"links\":[",
            "{\"interface\":\"%s\",\"kind\":\"wifi\",\"connected_s\":10,\"weak_s\":1,",
            "\"timed_out\":0,\"rtt_ms\":{\"min\":30.0,\"avg\":40.0,\"max\":%d.0},",
            "\"rtt_min_ms\":%d,\"naks\":%d,\"tx_bytes\":1000,\"tx_dropped\":0,",
            "\"reset\":false,\"wifi_signal_dbm\":-%d}]}}")
        .formatted(
            SESSION,
            seq,
            START.plusSeconds(seq * 10),
            samples,
            bitrateAvg - 100,
            bitrateAvg,
            bitrateAvg + 100,
            state,
            linkName,
            50 + seq,
            30 - seq,
            seq,
            60 + seq);
  }

  void putWindow(long seq, String state, double bitrate, int samples, String device) {
    Map<String, AttributeValue> item = new HashMap<>();
    item.put("pk", AttributeValue.fromS(StreamMetricsTable.windowsKey(SESSION)));
    item.put("sk", AttributeValue.fromS(StreamMetricsTable.windowSortKey(seq)));
    item.put("device_id", AttributeValue.fromS(device));
    item.put("stream_id", AttributeValue.fromS("pocket"));
    item.put("payload", AttributeValue.fromS(payload(seq, state, bitrate, samples, "wlan0")));
    table.put(item);
  }

  @BeforeEach
  void setUp() {
    when(devices.get(ID))
        .thenReturn(
            Optional.of(
                DeviceSummary.builder()
                    .deviceId(ID)
                    .thingName(DeviceDirectoryTest.THING)
                    .role(DeviceRole.TRANSCODER)
                    .status(DeviceStatus.ACTIVE)
                    .build()));
    table.put(session(OLD, START.plusSeconds(60)).toItem());
    table.put(session(SESSION, null).toItem());
    // Windows 0 to 6, without 3.
    for (long seq : new long[] {0, 1, 2, 4, 5, 6}) {
      putWindow(seq, seq == 6 ? "degraded" : "up", 6000 + seq * 10, 10, ID);
    }
  }

  GetStreamMetricsInput.Builder input() {
    return GetStreamMetricsInput.builder().deviceId(ID).streamId("pocket");
  }

  @Test
  void listsSessionsNewestFirstInPages() {
    ListStreamSessionsOutput first =
        reader.list(
            ListStreamSessionsInput.builder()
                .deviceId(ID)
                .streamId("pocket")
                .maxResults(1)
                .build());
    assertEquals(
        List.of(SESSION), first.getSessions().stream().map(StreamSession::getSessionId).toList());
    assertTrue(first.getNextToken() != null);
    assertFalse(table.queries.getLast().scanIndexForward());

    ListStreamSessionsOutput second =
        reader.list(
            ListStreamSessionsInput.builder()
                .deviceId(ID)
                .streamId("pocket")
                .maxResults(1)
                .nextToken(first.getNextToken())
                .build());
    assertEquals(
        List.of(OLD), second.getSessions().stream().map(StreamSession::getSessionId).toList());

    ListStreamSessionsOutput none =
        reader.list(ListStreamSessionsInput.builder().deviceId(ID).streamId("other").build());
    assertTrue(none.getSessions().isEmpty());
    assertNull(none.getNextToken());
    assertEquals(StreamMetricsReader.DEFAULT_SESSIONS, table.queries.getLast().limit());
  }

  @Test
  void summarizesTheLatestSession() {
    StreamSession session = reader.get(input().build()).getSession();

    assertEquals(SESSION, session.getSessionId());
    assertEquals("kenley", session.getOutputId());
    assertEquals(MetricsTransport.SRTLA, session.getTransport());
    assertEquals(START, session.getStartedAt());
    assertEquals(START.plusSeconds(60), session.getLastWindowAt());
    assertNull(session.getEndedAt());
    assertEquals(6, session.getWindowsReceived());
    assertEquals(1, session.getWindowsMissing());
    assertTrue(session.isWindowsAvailable());
    assertEquals(60, session.getLiveSeconds());
    assertEquals(6010.0, session.getEncoderBitrateKbps().getAvg(), 1e-9);
    assertEquals(6400.0, session.getEncoderBitrateKbps().getMax());
    assertEquals(2, session.getDroppedFrames());
    assertEquals(120.0, session.getMaxLinkRttMs());
    assertEquals(18, session.getTotalNaks());
    assertEquals(10, session.getDegradedLinkSeconds());
    assertEquals(Map.of("up", 50L, "degraded", 10L), session.getStateSeconds());
    assertEquals(
        List.of("eth0", "wlan0"), session.getLinks().stream().map(l -> l.getInterface()).toList());
    assertNull(session.getLinks().getFirst().getRttMs());
    assertEquals(45.0, session.getLinks().getLast().getRttMs().getAvg(), 1e-9);
    assertEquals(3600.0, session.getLinks().getLast().getBitrateKbps().getMax());
    assertFalse(reader.get(input().build()).hasWindows());
  }

  @Test
  void getsNamedSessionsAndSaysWhenTheirWindowsExpired() {
    StreamMetricsReader later =
        new StreamMetricsReader(
            devices,
            table,
            "StreamMetrics",
            Clock.fixed(Instant.parse("2027-01-20T00:00:00Z"), ZoneOffset.UTC));

    StreamSession old = later.get(input().sessionId(OLD).build()).getSession();

    assertEquals(OLD, old.getSessionId());
    assertEquals(START.plusSeconds(60), old.getEndedAt());
    assertFalse(old.isWindowsAvailable());
  }

  @Test
  void refusesMissingDevicesAndSessions() {
    assertThrows(DeviceNotFound.class, () -> reader.get(input().deviceId("d-unknown").build()));
    assertThrows(
        DeviceNotFound.class,
        () ->
            reader.list(
                ListStreamSessionsInput.builder().deviceId("d-unknown").streamId("x").build()));
    assertThrows(StreamSessionNotFound.class, () -> reader.get(input().streamId("other").build()));
    assertThrows(
        StreamSessionNotFound.class,
        () -> reader.get(input().sessionId("01JDA0000000000000000000S9").build()));
  }

  @Test
  void returnsWindowsAsSentInOrder() {
    // A window another device put under the same session ID isn't this session's.
    putWindow(7, "up", 9999, 10, "d-other");

    GetStreamMetricsOutput output = reader.get(input().windows(true).build());

    List<MetricsWindowEntry> windows = output.getWindows();
    assertEquals(
        List.of(0L, 1L, 2L, 4L, 5L, 6L), windows.stream().map(MetricsWindowEntry::getSeq).toList());
    assertNull(output.getNextToken());
    MetricsWindowEntry first = windows.getFirst();
    assertEquals(1, first.getWindows());
    assertEquals(START, first.getStart());
    assertEquals(10_000, first.getDurationMs());
    assertEquals(10, first.getSamples());
    assertFalse(first.isFinal());
    assertEquals(6000.0, first.getEncoder().getBitrateKbps().getAvg());
    assertEquals(1, first.getEncoder().getDropFrames());
    assertEquals(MetricsOutputState.UP, first.getState());
    assertEquals(2000, first.getNegotiatedLatencyMs());
    assertEquals(2, first.getTotalLinks());
    WindowLink link = first.getLinks().getFirst();
    assertEquals("wlan0", link.getInterface());
    assertEquals(50.0, link.getRttMs().getMax());
    assertEquals(-60, link.getWifiSignalDbm());
    assertEquals(MetricsOutputState.DEGRADED, windows.getLast().getState());
  }

  @Test
  void followsLiveSessionsAfterSeq() {
    List<MetricsWindowEntry> windows =
        reader.get(input().windows(true).afterSeq(4L).build()).getWindows();

    assertEquals(List.of(5L, 6L), windows.stream().map(MetricsWindowEntry::getSeq).toList());
    assertTrue(reader.get(input().windows(true).afterSeq(6L).build()).getWindows().isEmpty());
  }

  @Test
  void pagesWindows() {
    GetStreamMetricsOutput first = reader.get(input().windows(true).maxResults(4).build());
    assertEquals(
        List.of(0L, 1L, 2L, 4L),
        first.getWindows().stream().map(MetricsWindowEntry::getSeq).toList());

    GetStreamMetricsOutput second =
        reader.get(input().windows(true).maxResults(4).nextToken(first.getNextToken()).build());
    assertEquals(
        List.of(5L, 6L), second.getWindows().stream().map(MetricsWindowEntry::getSeq).toList());
    assertNull(second.getNextToken());
  }

  @Test
  void mergesWindowsIntoBuckets() {
    // 1-minute buckets: 20:00:00-20:00:59 holds windows 0 to 5; window 6 starts the next.
    putWindow(3, "down", 6030, 0, ID);

    List<MetricsWindowEntry> buckets =
        reader.get(input().windows(true).step(MetricsStep.ONE_MINUTE).build()).getWindows();

    assertEquals(2, buckets.size());
    MetricsWindowEntry minute = buckets.getFirst();
    assertEquals(0, minute.getSeq());
    assertEquals(6, minute.getWindows());
    assertEquals(60_000, minute.getDurationMs());
    assertEquals(50, minute.getSamples());
    // The last window's state.
    assertEquals(MetricsOutputState.UP, minute.getState());
    // Lowest minimum, highest maximum, and the average weighted by samples (window 3 has none).
    assertEquals(5900.0, minute.getEncoder().getBitrateKbps().getMin());
    assertEquals(6150.0, minute.getEncoder().getBitrateKbps().getMax());
    assertEquals(
        (6000 + 6010 + 6020 + 6040 + 6050) / 5.0,
        minute.getEncoder().getBitrateKbps().getAvg(),
        1e-9);
    assertEquals(6, minute.getEncoder().getDropFrames());
    WindowLink link = minute.getLinks().getFirst();
    assertEquals(60, link.getConnectedSeconds());
    assertEquals(6, link.getWeakSeconds());
    assertEquals(0 + 1 + 2 + 3 + 4 + 5, link.getNaks());
    assertEquals(6000, link.getTxBytes());
    assertEquals(55.0, link.getRttMs().getMax());
    assertEquals(25, link.getRttMinMs());
    assertEquals(-65, link.getWifiSignalDbm());
    assertEquals(1, minute.getActiveLinks().getMin());
    assertEquals(6, buckets.getLast().getSeq());
    assertEquals(1, buckets.getLast().getWindows());

    // Five minutes: one bucket.
    assertEquals(
        1,
        reader
            .get(input().windows(true).step(MetricsStep.FIVE_MINUTES).build())
            .getWindows()
            .size());
    // Ten seconds: as sent.
    assertEquals(
        7,
        reader
            .get(input().windows(true).step(MetricsStep.TEN_SECONDS).build())
            .getWindows()
            .size());
  }

  @Test
  void averagesBucketsWithoutSamplesPlainly() {
    table.items.keySet().removeIf(key -> key.contains("|W#"));
    putWindow(0, "no_uplinks", 100, 0, ID);
    putWindow(1, "no_uplinks", 300, 0, ID);

    MetricsWindowEntry bucket =
        reader
            .get(input().windows(true).step(MetricsStep.ONE_MINUTE).build())
            .getWindows()
            .getFirst();

    assertEquals(200.0, bucket.getEncoder().getBitrateKbps().getAvg());
    assertEquals(0, bucket.getSamples());
  }

  @Test
  void pagesBucketsWithoutCuttingOne() {
    for (long seq = 7; seq < 30; seq++) {
      putWindow(seq, "up", 6000, 10, ID);
    }
    GetStreamMetricsOutput first =
        reader.get(input().windows(true).step(MetricsStep.ONE_MINUTE).maxResults(2).build());
    assertEquals(
        List.of(0L, 6L), first.getWindows().stream().map(MetricsWindowEntry::getSeq).toList());
    assertEquals(5, first.getWindows().getFirst().getWindows());
    assertEquals(6, first.getWindows().getLast().getWindows());

    GetStreamMetricsOutput second =
        reader.get(
            input()
                .windows(true)
                .step(MetricsStep.ONE_MINUTE)
                .maxResults(2)
                .nextToken(first.getNextToken())
                .build());
    assertEquals(
        List.of(12L, 18L), second.getWindows().stream().map(MetricsWindowEntry::getSeq).toList());
    GetStreamMetricsOutput third =
        reader.get(
            input()
                .windows(true)
                .step(MetricsStep.ONE_MINUTE)
                .maxResults(2)
                .nextToken(second.getNextToken())
                .build());
    assertEquals(
        List.of(24L), third.getWindows().stream().map(MetricsWindowEntry::getSeq).toList());
    assertNull(third.getNextToken());
  }

  @Test
  void refusesTokensItDidNotMake() {
    for (String token :
        new String[] {"%%%", "bm9wZQ", encode("01JDA0000000000000000000S1:x"), encode("x:1")}) {
      assertThrows(
          ValidationException.class,
          () -> reader.get(input().windows(true).nextToken(token).build()),
          token);
    }
    assertThrows(
        ValidationException.class,
        () ->
            reader.get(
                input().windows(true).sessionId(OLD).nextToken(encode(SESSION + ":1")).build()));
    assertThrows(
        ValidationException.class,
        () ->
            reader.list(
                ListStreamSessionsInput.builder()
                    .deviceId(ID)
                    .streamId("pocket")
                    .nextToken(encode("not a ulid"))
                    .build()));
    assertThrows(
        ValidationException.class,
        () -> reader.get(input().windows(true).step(MetricsStep.unknown("2h")).build()));
  }

  static String encode(String text) {
    return java.util.Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }
}
