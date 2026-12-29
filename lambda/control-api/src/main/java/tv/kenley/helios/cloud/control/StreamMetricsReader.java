package tv.kenley.helios.cloud.control;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.smithy.java.framework.model.ValidationException;
import software.amazon.smithy.java.json.JsonCodec;
import tv.kenley.helios.cloud.common.SessionRecord;
import tv.kenley.helios.cloud.common.StreamMetricsTable;
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.GetStreamMetricsInput;
import tv.kenley.helios.cloud.control.model.GetStreamMetricsOutput;
import tv.kenley.helios.cloud.control.model.ListStreamSessionsInput;
import tv.kenley.helios.cloud.control.model.ListStreamSessionsOutput;
import tv.kenley.helios.cloud.control.model.MetricSummary;
import tv.kenley.helios.cloud.control.model.MetricsTransport;
import tv.kenley.helios.cloud.control.model.MetricsWindowEntry;
import tv.kenley.helios.cloud.control.model.SessionLink;
import tv.kenley.helios.cloud.control.model.StreamSession;
import tv.kenley.helios.cloud.control.model.StreamSessionNotFound;
import tv.kenley.helios.cloud.events.model.StreamMetricsInput;

/**
 * The stream metrics reads (LLD 15, section 6): {@code ListStreamSessions} and {@code
 * GetStreamMetrics}, from the {@code StreamMetrics} table the stream-metrics Lambda writes ({@link
 * StreamMetricsTable}). They work while the device is offline: nothing here asks it.
 */
final class StreamMetricsReader {
  /** Sessions on a page when the caller doesn't say. */
  static final int DEFAULT_SESSIONS = 20;

  /** Windows or buckets on a page when the caller doesn't say: the most there may be. */
  static final int MAX_WINDOWS = 500;

  /**
   * The most windows one call reads: about 13 hours at 10 s, a few MB. A page with buckets of 5
   * minutes can need more; it ends early, with a {@code nextToken}.
   */
  static final int MAX_WINDOWS_READ = 5_000;

  private static final Pattern ULID = Pattern.compile("^[0-9A-HJKMNP-TV-Z]{26}$");

  /** As the stream-metrics Lambda writes payloads: member names as modelled. */
  private static final JsonCodec CODEC =
      JsonCodec.builder().useJsonName(true).useTimestampFormat(true).build();

  private final DeviceDirectory devices;
  private final DynamoDbClient db;
  private final String table;
  private final Clock clock;

  StreamMetricsReader(DeviceDirectory devices, DynamoDbClient db, String table, Clock clock) {
    this.devices = devices;
    this.db = db;
    this.table = table;
    this.clock = clock;
  }

  /** A stream's sessions, newest first. */
  ListStreamSessionsOutput list(ListStreamSessionsInput input) {
    String deviceId = device(input.getDeviceId());
    QueryRequest.Builder query =
        sessionsQuery(deviceId, input.getStreamId())
            .limit(input.getMaxResults() == null ? DEFAULT_SESSIONS : input.getMaxResults());
    if (input.getNextToken() != null) {
      String session = sessionToken(input.getNextToken());
      query.exclusiveStartKey(
          Map.of(
              StreamMetricsTable.PK,
              AttributeValue.fromS(StreamMetricsTable.sessionsKey(deviceId, input.getStreamId())),
              StreamMetricsTable.SK,
              AttributeValue.fromS(StreamMetricsTable.sessionSortKey(session))));
    }
    QueryResponse response = db.query(query.build());
    List<StreamSession> sessions =
        response.items().stream().map(item -> session(SessionRecord.fromItem(item))).toList();
    String next = null;
    if (response.hasLastEvaluatedKey() && !response.lastEvaluatedKey().isEmpty()) {
      next =
          encode(
              response
                  .lastEvaluatedKey()
                  .get(StreamMetricsTable.SK)
                  .s()
                  .substring(StreamMetricsTable.sessionSortKeyPrefix().length()));
    }
    return ListStreamSessionsOutput.builder().sessions(sessions).nextToken(next).build();
  }

  /** A session's summary (the latest, unless one is named) and, if asked, its windows. */
  GetStreamMetricsOutput get(GetStreamMetricsInput input) {
    String deviceId = device(input.getDeviceId());
    String streamId = input.getStreamId();
    WindowToken token = input.getNextToken() == null ? null : windowToken(input.getNextToken());
    if (token != null
        && input.getSessionId() != null
        && !token.sessionId().equals(input.getSessionId())) {
      throw invalid("nextToken is for another session.");
    }
    String sessionId = token != null ? token.sessionId() : input.getSessionId();
    SessionRecord record =
        sessionId == null ? latest(deviceId, streamId) : named(deviceId, streamId, sessionId);
    GetStreamMetricsOutput.Builder output =
        GetStreamMetricsOutput.builder().session(session(record));
    if (!Boolean.TRUE.equals(input.isWindows())) {
      return output.build();
    }
    Long after = token != null ? Long.valueOf(token.afterSeq()) : input.getAfterSeq();
    long stepMs = input.getStep() == null ? 0 : stepMs(input.getStep().getValue());
    int pageSize = input.getMaxResults() == null ? MAX_WINDOWS : input.getMaxResults();
    Page page = windows(record, after, stepMs, pageSize);
    return output
        .windows(page.windows())
        .nextToken(
            page.lastSeq() == null ? null : encode(record.sessionId() + ":" + page.lastSeq()))
        .build();
  }

  private record Page(List<MetricsWindowEntry> windows, Long lastSeq) {}

  private record WindowToken(String sessionId, long afterSeq) {}

  /**
   * Up to {@code pageSize} entries after {@code after}: buckets of {@code stepMs} (aligned to the
   * epoch), or single windows if it's 0. A bucket is only returned once the next one has started,
   * so it's never cut between pages.
   */
  private Page windows(SessionRecord record, Long after, long stepMs, int pageSize) {
    List<WindowBucket> buckets = new ArrayList<>();
    List<Long> lastSeqs = new ArrayList<>();
    long currentKey = Long.MIN_VALUE;
    Map<String, AttributeValue> start = null;
    int read = 0;
    boolean more = true;
    while (more && buckets.size() <= pageSize && read < MAX_WINDOWS_READ) {
      Map<String, AttributeValue> values = new HashMap<>();
      values.put(":pk", AttributeValue.fromS(StreamMetricsTable.windowsKey(record.sessionId())));
      values.put(":device", AttributeValue.fromS(record.deviceId()));
      values.put(":stream", AttributeValue.fromS(record.streamId()));
      String keyCondition;
      if (after == null) {
        keyCondition = "pk = :pk AND begins_with(sk, :w)";
        values.put(":w", AttributeValue.fromS("W#"));
      } else {
        keyCondition = "pk = :pk AND sk > :after";
        values.put(":after", AttributeValue.fromS(StreamMetricsTable.windowSortKey(after)));
      }
      QueryRequest.Builder query =
          QueryRequest.builder()
              .tableName(table)
              .keyConditionExpression(keyCondition)
              // A session ID alone doesn't say whose windows they are.
              .filterExpression("device_id = :device AND stream_id = :stream")
              .expressionAttributeValues(values)
              .projectionExpression(StreamMetricsTable.WINDOW_PAYLOAD)
              .limit(Math.min(MAX_WINDOWS_READ - read, stepMs == 0 ? pageSize + 1 : 1_000));
      if (start != null) {
        query.exclusiveStartKey(start);
      }
      QueryResponse response = db.query(query.build());
      read += response.scannedCount() == null ? response.items().size() : response.scannedCount();
      for (Map<String, AttributeValue> item : response.items()) {
        StreamMetricsInput window = parse(item.get(StreamMetricsTable.WINDOW_PAYLOAD).s());
        long key =
            stepMs == 0 ? window.getSeq() : window.getWindow().getStart().toEpochMilli() / stepMs;
        if (buckets.isEmpty() || key != currentKey) {
          buckets.add(new WindowBucket(window));
          lastSeqs.add(window.getSeq());
          currentKey = key;
        } else {
          buckets.getLast().add(window);
          lastSeqs.set(lastSeqs.size() - 1, window.getSeq());
        }
      }
      start = response.hasLastEvaluatedKey() ? response.lastEvaluatedKey() : null;
      more = start != null && !start.isEmpty();
    }
    // The last bucket may go on in windows not read yet: keep it for the next page.
    int complete = more ? buckets.size() - 1 : buckets.size();
    int count = Math.min(pageSize, complete);
    if (count <= 0 && more && !buckets.isEmpty()) {
      // A bucket bigger than one call reads: return it as far as it goes.
      count = 1;
    }
    boolean next = more || count < buckets.size();
    return new Page(
        buckets.subList(0, Math.max(count, 0)).stream().map(WindowBucket::entry).toList(),
        next && count > 0 ? lastSeqs.get(count - 1) : null);
  }

  private static StreamMetricsInput parse(String json) {
    StreamMetricsInput.Builder builder = StreamMetricsInput.builder();
    builder.deserialize(CODEC.createDeserializer(json.getBytes(StandardCharsets.UTF_8)));
    return builder.build();
  }

  private static long stepMs(String step) {
    return switch (step) {
      case "10s" -> Duration.ofSeconds(10).toMillis();
      case "1m" -> Duration.ofMinutes(1).toMillis();
      case "5m" -> Duration.ofMinutes(5).toMillis();
      default -> throw invalid("step must be 10s, 1m or 5m.");
    };
  }

  private SessionRecord latest(String deviceId, String streamId) {
    List<Map<String, AttributeValue>> items =
        db.query(sessionsQuery(deviceId, streamId).limit(1).build()).items();
    if (items.isEmpty()) {
      throw StreamSessionNotFound.builder()
          .message("Stream " + streamId + " has no metrics sessions.")
          .build();
    }
    return SessionRecord.fromItem(items.getFirst());
  }

  private SessionRecord named(String deviceId, String streamId, String sessionId) {
    Map<String, AttributeValue> item =
        db.getItem(
                GetItemRequest.builder()
                    .tableName(table)
                    .key(
                        Map.of(
                            StreamMetricsTable.PK,
                            AttributeValue.fromS(
                                StreamMetricsTable.sessionsKey(deviceId, streamId)),
                            StreamMetricsTable.SK,
                            AttributeValue.fromS(StreamMetricsTable.sessionSortKey(sessionId))))
                    .build())
            .item();
    if (item == null || item.isEmpty()) {
      throw StreamSessionNotFound.builder()
          .message("Stream " + streamId + " has no metrics session " + sessionId + ".")
          .build();
    }
    return SessionRecord.fromItem(item);
  }

  private QueryRequest.Builder sessionsQuery(String deviceId, String streamId) {
    return QueryRequest.builder()
        .tableName(table)
        .keyConditionExpression("pk = :pk AND begins_with(sk, :session)")
        .expressionAttributeValues(
            Map.of(
                ":pk", AttributeValue.fromS(StreamMetricsTable.sessionsKey(deviceId, streamId)),
                ":session", AttributeValue.fromS(StreamMetricsTable.sessionSortKeyPrefix())))
        // ULIDs sort by time: newest first.
        .scanIndexForward(false);
  }

  private String device(String deviceId) {
    return devices
        .get(deviceId)
        .orElseThrow(() -> DeviceNotFound.builder().message("No device " + deviceId + ".").build())
        .getDeviceId();
  }

  /** A summary as the API returns it. */
  private StreamSession session(SessionRecord record) {
    Map<String, Long> stateSeconds = new TreeMap<>();
    record.stateMs().forEach((state, ms) -> stateSeconds.put(state, ms / 1000));
    List<SessionLink> links = new ArrayList<>();
    new TreeMap<>(record.links())
        .forEach((name, link) ->
            links.add(
                SessionLink.builder()
                    .interfaceMember(name)
                    .kind(link.kind())
                    .connectedSeconds(link.connectedS())
                    .weakSeconds(link.weakS())
                    .rttMs(summary(link.rttSum(), link.rttSamples(), link.rttMax()))
                    .bitrateKbps(
                        summary(link.bitrateSum(), link.bitrateSamples(), link.bitrateMax()))
                    .naks(link.naks())
                    .txBytes(link.txBytes())
                    .build()));
    return StreamSession.builder()
        .sessionId(record.sessionId())
        .streamId(record.streamId())
        .outputId(record.outputId())
        .transport(record.transport() == null ? null : MetricsTransport.from(record.transport()))
        .startedAt(record.startedAt())
        .lastWindowAt(record.lastWindowAt())
        .endedAt(record.endedAt())
        .windowsReceived(record.windowsReceived())
        .windowsMissing(record.windowsMissing())
        .windowsAvailable(
            record
                .lastWindowAt()
                .plus(StreamMetricsTable.WINDOW_RETENTION)
                .isAfter(clock.instant()))
        .liveSeconds(record.liveMs() / 1000)
        .encoderBitrateKbps(
            summary(record.bitrateSum(), record.bitrateSamples(), record.bitrateMax()))
        .droppedFrames(record.droppedFrames())
        .maxLinkRttMs(record.maxLinkRttMs())
        .totalNaks(record.totalNaks())
        .degradedLinkSeconds(record.degradedLinkMs() / 1000)
        .stateSeconds(stateSeconds)
        .links(links)
        .build();
  }

  private static MetricSummary summary(double sum, long samples, Double max) {
    if (samples == 0 || max == null) {
      return null;
    }
    return MetricSummary.builder().avg(sum / samples).max(max).build();
  }

  private static String encode(String value) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(value.getBytes(StandardCharsets.UTF_8));
  }

  private static String decode(String token) {
    try {
      return new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      throw invalid("nextToken isn't one this API returned.");
    }
  }

  private static String sessionToken(String token) {
    String session = decode(token);
    if (!ULID.matcher(session).matches()) {
      throw invalid("nextToken isn't one this API returned.");
    }
    return session;
  }

  private static WindowToken windowToken(String token) {
    String[] parts = decode(token).split(":", -1);
    if (parts.length != 2
        || !ULID.matcher(parts[0]).matches()
        || !parts[1].matches("[0-9]{1,19}")) {
      throw invalid("nextToken isn't one this API returned.");
    }
    try {
      return new WindowToken(parts[0], Long.parseLong(parts[1]));
    } catch (NumberFormatException e) {
      throw invalid("nextToken isn't one this API returned.");
    }
  }

  private static ValidationException invalid(String message) {
    return ValidationException.builder().message(message).build();
  }
}
