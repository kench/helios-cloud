package tv.kenley.helios.cloud.common;

import java.time.Duration;

/**
 * The layout of the {@code StreamMetrics} table (LLD 15, section 5.5): the stream-metrics Lambda
 * writes it, the Control API reads it. Two kinds of items share the table:
 *
 * <ul>
 *   <li>a session summary: {@code pk} {@code DEVICE#<device>#STREAM#<stream>}, {@code sk} {@code
 *       SESSION#<session>} ({@link SessionRecord}), kept {@link #SESSION_RETENTION};
 *   <li>a window: {@code pk} {@code SESSION#<session>}, {@code sk} {@code W#<seq>} with the seq
 *       zero-padded to 19 digits (every {@code long}), so windows sort by seq; it holds the event's
 *       payload as JSON, kept {@link #WINDOW_RETENTION}.
 * </ul>
 *
 * <p>Both carry {@code expires_at} (epoch seconds) for DynamoDB's TTL.
 */
public final class StreamMetricsTable {
  /** The partition key. */
  public static final String PK = "pk";

  /** The sort key. */
  public static final String SK = "sk";

  /** The TTL attribute: epoch seconds. */
  public static final String EXPIRES_AT = "expires_at";

  /** How long windows are kept, from their start (owner, 2026-12-28). */
  public static final Duration WINDOW_RETENTION = Duration.ofDays(14);

  /** How long session summaries are kept, from their latest window (owner, 2026-12-28). */
  public static final Duration SESSION_RETENTION = Duration.ofDays(28);

  /** A window's device ID (a session ID alone doesn't say whose it is). */
  public static final String WINDOW_DEVICE = "device_id";

  /** A window's stream. */
  public static final String WINDOW_STREAM = "stream_id";

  /** A window's seq, as a number. */
  public static final String WINDOW_SEQ = "seq";

  /** A window's start, RFC 3339. */
  public static final String WINDOW_START = "start";

  /** When AWS IoT received the window, RFC 3339. */
  public static final String WINDOW_RECEIVED_AT = "received_at";

  /** The window's payload: the event's {@code payload} as JSON, without unknown members. */
  public static final String WINDOW_PAYLOAD = "payload";

  private static final String SESSION_PREFIX = "SESSION#";
  private static final String WINDOW_PREFIX = "W#";

  private StreamMetricsTable() {}

  /** The partition key of a stream's session summaries. */
  public static String sessionsKey(String deviceId, String streamId) {
    return "DEVICE#" + deviceId + "#STREAM#" + streamId;
  }

  /** A session summary's sort key. */
  public static String sessionSortKey(String sessionId) {
    return SESSION_PREFIX + sessionId;
  }

  /** The prefix of every session summary's sort key, for queries. */
  public static String sessionSortKeyPrefix() {
    return SESSION_PREFIX;
  }

  /** The partition key of a session's windows. */
  public static String windowsKey(String sessionId) {
    return SESSION_PREFIX + sessionId;
  }

  /** A window's sort key: {@code W#} and the seq, zero-padded to 19 digits. */
  public static String windowSortKey(long seq) {
    if (seq < 0) {
      throw new IllegalArgumentException("seq must not be negative: " + seq);
    }
    return String.format("%s%019d", WINDOW_PREFIX, seq);
  }
}
