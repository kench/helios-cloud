package tv.kenley.helios.cloud.common;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * A stream metrics session's summary as the {@code StreamMetrics} table holds it (LLD 15, section
 * 5.5; {@link StreamMetricsTable}). It keeps sums and sample counts rather than averages, so each
 * window can be added exactly once; the Control API turns it into a {@code StreamSession}.
 *
 * @param deviceId the device's ID
 * @param streamId the stream
 * @param sessionId the session's ULID
 * @param outputId the output, from the latest window (highest seq)
 * @param transport {@code srt} or {@code srtla}, from the latest window
 * @param state the output's state at the end of the latest window
 * @param startedAt the earliest window start received
 * @param lastWindowAt the end of the latest window
 * @param endedAt the end of the final window, or {@code null} while none has come
 * @param lastSeq the highest seq received
 * @param windowsReceived windows received, each once
 * @param liveMs the time the windows received cover, ms
 * @param bitrateSum the encoder's average bitrate times samples, summed over windows
 * @param bitrateSamples the samples in {@code bitrateSum}
 * @param bitrateMax the highest encoder bitrate, or {@code null} if no window had one
 * @param droppedFrames frames the encoder dropped
 * @param maxLinkRttMs the highest RTT of any link, or {@code null} if no window had one
 * @param totalNaks NAKs over all links
 * @param degradedLinkMs time in windows with fewer links connected than the output has, ms
 * @param stateMs time in windows that ended in each output state, ms
 * @param links each link seen, by interface
 * @param version the optimistic lock: one more on every write
 */
public record SessionRecord(
    String deviceId,
    String streamId,
    String sessionId,
    String outputId,
    String transport,
    String state,
    Instant startedAt,
    Instant lastWindowAt,
    Instant endedAt,
    long lastSeq,
    long windowsReceived,
    long liveMs,
    double bitrateSum,
    long bitrateSamples,
    Double bitrateMax,
    long droppedFrames,
    Double maxLinkRttMs,
    long totalNaks,
    long degradedLinkMs,
    Map<String, Long> stateMs,
    Map<String, Link> links,
    long version) {

  /** The version attribute, for the optimistic lock's condition. */
  public static final String VERSION = "version";

  /**
   * A link's figures over the session.
   *
   * @param kind the interface's kind, from the latest window that had it
   * @param connectedS seconds connected
   * @param weakS seconds marked weak
   * @param rttSum the link's average RTT times samples, summed
   * @param rttSamples the samples in {@code rttSum}
   * @param rttMax the highest RTT, or {@code null}
   * @param bitrateSum the link's average bitrate times samples, summed
   * @param bitrateSamples the samples in {@code bitrateSum}
   * @param bitrateMax the highest bitrate, or {@code null}
   * @param naks NAKs received
   * @param txBytes bytes the interface sent
   */
  public record Link(
      String kind,
      long connectedS,
      long weakS,
      double rttSum,
      long rttSamples,
      Double rttMax,
      double bitrateSum,
      long bitrateSamples,
      Double bitrateMax,
      long naks,
      long txBytes) {}

  /** Copies the maps, so the record can't change. */
  public SessionRecord {
    stateMs = Map.copyOf(stateMs);
    links = Map.copyOf(links);
  }

  /** Windows missing: gaps in seq from 0 up to the latest. */
  public long windowsMissing() {
    return Math.max(0, lastSeq + 1 - windowsReceived);
  }

  /** This summary as a table item, with its keys and TTL. */
  public Map<String, AttributeValue> toItem() {
    Map<String, AttributeValue> item = new HashMap<>();
    item.put(StreamMetricsTable.PK, str(StreamMetricsTable.sessionsKey(deviceId, streamId)));
    item.put(StreamMetricsTable.SK, str(StreamMetricsTable.sessionSortKey(sessionId)));
    item.put(
        StreamMetricsTable.EXPIRES_AT,
        num(lastWindowAt.plus(StreamMetricsTable.SESSION_RETENTION).getEpochSecond()));
    item.put("device_id", str(deviceId));
    item.put("stream_id", str(streamId));
    item.put("session_id", str(sessionId));
    item.put("output_id", str(outputId));
    item.put("transport", str(transport));
    item.put("state", str(state));
    item.put("started_at", str(startedAt.toString()));
    item.put("last_window_at", str(lastWindowAt.toString()));
    if (endedAt != null) {
      item.put("ended_at", str(endedAt.toString()));
    }
    item.put("last_seq", num(lastSeq));
    item.put("windows_received", num(windowsReceived));
    item.put("live_ms", num(liveMs));
    item.put("bitrate_sum", num(bitrateSum));
    item.put("bitrate_samples", num(bitrateSamples));
    if (bitrateMax != null) {
      item.put("bitrate_max", num(bitrateMax));
    }
    item.put("dropped_frames", num(droppedFrames));
    if (maxLinkRttMs != null) {
      item.put("max_link_rtt_ms", num(maxLinkRttMs));
    }
    item.put("total_naks", num(totalNaks));
    item.put("degraded_link_ms", num(degradedLinkMs));
    Map<String, AttributeValue> states = new TreeMap<>();
    stateMs.forEach((name, ms) -> states.put(name, num(ms)));
    item.put("state_ms", AttributeValue.fromM(states));
    Map<String, AttributeValue> linkItems = new TreeMap<>();
    links.forEach((name, link) -> linkItems.put(name, AttributeValue.fromM(linkItem(link))));
    item.put("links", AttributeValue.fromM(linkItems));
    item.put(VERSION, num(version));
    return item;
  }

  /**
   * The summary in {@code item}, as {@link #toItem} writes it.
   *
   * @throws IllegalArgumentException if a required attribute is missing
   */
  public static SessionRecord fromItem(Map<String, AttributeValue> item) {
    Map<String, Long> states = new TreeMap<>();
    map(item, "state_ms").forEach((name, ms) -> states.put(name, Long.parseLong(ms.n())));
    Map<String, Link> links = new TreeMap<>();
    map(item, "links").forEach((name, link) -> links.put(name, link(link.m())));
    return new SessionRecord(
        string(item, "device_id"),
        string(item, "stream_id"),
        string(item, "session_id"),
        optionalString(item, "output_id"),
        optionalString(item, "transport"),
        optionalString(item, "state"),
        Instant.parse(string(item, "started_at")),
        Instant.parse(string(item, "last_window_at")),
        item.containsKey("ended_at") ? Instant.parse(string(item, "ended_at")) : null,
        whole(item, "last_seq"),
        whole(item, "windows_received"),
        whole(item, "live_ms"),
        decimal(item, "bitrate_sum"),
        whole(item, "bitrate_samples"),
        optionalDecimal(item, "bitrate_max"),
        whole(item, "dropped_frames"),
        optionalDecimal(item, "max_link_rtt_ms"),
        whole(item, "total_naks"),
        whole(item, "degraded_link_ms"),
        states,
        links,
        whole(item, VERSION));
  }

  private static Map<String, AttributeValue> linkItem(Link link) {
    Map<String, AttributeValue> item = new TreeMap<>();
    item.put("kind", str(link.kind()));
    item.put("connected_s", num(link.connectedS()));
    item.put("weak_s", num(link.weakS()));
    item.put("rtt_sum", num(link.rttSum()));
    item.put("rtt_samples", num(link.rttSamples()));
    if (link.rttMax() != null) {
      item.put("rtt_max", num(link.rttMax()));
    }
    item.put("bitrate_sum", num(link.bitrateSum()));
    item.put("bitrate_samples", num(link.bitrateSamples()));
    if (link.bitrateMax() != null) {
      item.put("bitrate_max", num(link.bitrateMax()));
    }
    item.put("naks", num(link.naks()));
    item.put("tx_bytes", num(link.txBytes()));
    return item;
  }

  private static Link link(Map<String, AttributeValue> item) {
    return new Link(
        string(item, "kind"),
        whole(item, "connected_s"),
        whole(item, "weak_s"),
        decimal(item, "rtt_sum"),
        whole(item, "rtt_samples"),
        optionalDecimal(item, "rtt_max"),
        decimal(item, "bitrate_sum"),
        whole(item, "bitrate_samples"),
        optionalDecimal(item, "bitrate_max"),
        whole(item, "naks"),
        whole(item, "tx_bytes"));
  }

  private static AttributeValue str(String value) {
    return AttributeValue.fromS(value);
  }

  private static AttributeValue num(long value) {
    return AttributeValue.fromN(Long.toString(value));
  }

  private static AttributeValue num(double value) {
    // Plain digits: DynamoDB numbers take no exponent from Double.toString's 1.0E10 form.
    return AttributeValue.fromN(BigDecimal.valueOf(value).toPlainString());
  }

  private static AttributeValue required(Map<String, AttributeValue> item, String name) {
    AttributeValue value = item.get(name);
    if (value == null) {
      throw new IllegalArgumentException("session item has no " + name);
    }
    return value;
  }

  private static String string(Map<String, AttributeValue> item, String name) {
    return required(item, name).s();
  }

  private static String optionalString(Map<String, AttributeValue> item, String name) {
    AttributeValue value = item.get(name);
    return value == null ? null : value.s();
  }

  private static long whole(Map<String, AttributeValue> item, String name) {
    return Long.parseLong(required(item, name).n());
  }

  private static double decimal(Map<String, AttributeValue> item, String name) {
    return Double.parseDouble(required(item, name).n());
  }

  private static Double optionalDecimal(Map<String, AttributeValue> item, String name) {
    AttributeValue value = item.get(name);
    return value == null ? null : Double.valueOf(value.n());
  }

  private static Map<String, AttributeValue> map(Map<String, AttributeValue> item, String name) {
    AttributeValue value = item.get(name);
    return value == null || !value.hasM() ? Map.of() : value.m();
  }
}
