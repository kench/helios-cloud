package tv.kenley.helios.cloud.metrics;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BinaryOperator;
import tv.kenley.helios.cloud.common.SessionRecord;
import tv.kenley.helios.cloud.events.model.EncoderMetrics;
import tv.kenley.helios.cloud.events.model.LinkCountRange;
import tv.kenley.helios.cloud.events.model.LinkMetrics;
import tv.kenley.helios.cloud.events.model.MetricRange;
import tv.kenley.helios.cloud.events.model.OutputMetrics;
import tv.kenley.helios.cloud.events.model.StreamMetricsInput;

/**
 * Adds a window to its session's summary (LLD 15, section 5.3). Windows can come in any order and
 * late (the queue doesn't keep order, and a device replays its offline queue), so the fields that
 * describe "now" (output, transport, state, the latest window's end) come from the highest seq, the
 * start from the earliest window, and everything else is a sum or an extreme. The caller makes sure
 * each window is added once.
 */
final class Sessions {
  private Sessions() {}

  /** {@code current} (or a new session, if {@code null}) with {@code window} added. */
  static SessionRecord add(SessionRecord current, String deviceId, StreamMetricsInput window) {
    OutputMetrics output = window.getOutput();
    Instant start = window.getWindow().getStart();
    long durationMs = window.getWindow().getDurationMs();
    final Instant end = start.plusMillis(durationMs);
    long samples = window.getWindow().getSamples();
    long seq = window.getSeq();
    boolean latest = current == null || seq >= current.lastSeq();

    double bitrateSum = current == null ? 0 : current.bitrateSum();
    long bitrateSamples = current == null ? 0 : current.bitrateSamples();
    Double bitrateMax = current == null ? null : current.bitrateMax();
    long droppedFrames = current == null ? 0 : current.droppedFrames();
    EncoderMetrics encoder = window.getEncoder();
    if (encoder != null) {
      MetricRange bitrate = encoder.getBitrateKbps();
      if (bitrate != null && samples > 0) {
        bitrateSum += bitrate.getAvg() * samples;
        bitrateSamples += samples;
        bitrateMax = max(bitrateMax, bitrate.getMax());
      }
      if (encoder.getDropFrames() != null) {
        droppedFrames += encoder.getDropFrames();
      }
    }

    Double maxLinkRtt = current == null ? null : current.maxLinkRttMs();
    long totalNaks = current == null ? 0 : current.totalNaks();
    Map<String, SessionRecord.Link> links =
        current == null ? new HashMap<>() : new HashMap<>(current.links());
    for (LinkMetrics link : output.getLinks()) {
      if (link.getRttMs() != null) {
        maxLinkRtt = max(maxLinkRtt, link.getRttMs().getMax());
      }
      totalNaks += orZero(link.getNaks());
      links.merge(link.getInterface(), link(link, samples), latest ? newer() : older());
    }

    LinkCountRange active = output.getActiveLinks();
    boolean degraded =
        active != null
            && output.getTotalLinks() != null
            && active.getMin() < output.getTotalLinks();
    Map<String, Long> stateMs =
        current == null ? new HashMap<>() : new HashMap<>(current.stateMs());
    stateMs.merge(output.getState().getValue(), durationMs, Long::sum);

    return new SessionRecord(
        deviceId,
        window.getStreamId(),
        window.getSessionId(),
        latest ? output.getId() : current.outputId(),
        latest ? output.getTransport().getValue() : current.transport(),
        latest ? output.getState().getValue() : current.state(),
        current == null || start.isBefore(current.startedAt()) ? start : current.startedAt(),
        latest ? end : current.lastWindowAt(),
        window.isFinal() ? end : current == null ? null : current.endedAt(),
        latest ? seq : current.lastSeq(),
        (current == null ? 0 : current.windowsReceived()) + 1,
        (current == null ? 0 : current.liveMs()) + durationMs,
        bitrateSum,
        bitrateSamples,
        bitrateMax,
        droppedFrames,
        maxLinkRtt,
        totalNaks,
        (current == null ? 0 : current.degradedLinkMs()) + (degraded ? durationMs : 0),
        stateMs,
        links,
        current == null ? 1 : current.version() + 1);
  }

  /** One window's figures for a link. */
  private static SessionRecord.Link link(LinkMetrics link, long samples) {
    MetricRange rtt = link.getRttMs();
    MetricRange bitrate = link.getBitrateKbps();
    boolean rttCounted = rtt != null && samples > 0;
    boolean bitrateCounted = bitrate != null && samples > 0;
    return new SessionRecord.Link(
        link.getKind(),
        link.getConnectedS(),
        orZero(link.getWeakS()),
        rttCounted ? rtt.getAvg() * samples : 0,
        rttCounted ? samples : 0,
        rtt == null ? null : rtt.getMax(),
        bitrateCounted ? bitrate.getAvg() * samples : 0,
        bitrateCounted ? samples : 0,
        bitrate == null ? null : bitrate.getMax(),
        orZero(link.getNaks()),
        orZero(link.getTxBytes()));
  }

  /** Adds a newer window's link figures: its kind wins. */
  private static BinaryOperator<SessionRecord.Link> newer() {
    return (old, added) -> sum(old, added, added.kind());
  }

  /** Adds an older (late) window's link figures: the kind already held wins. */
  private static BinaryOperator<SessionRecord.Link> older() {
    return (old, added) -> sum(old, added, old.kind());
  }

  private static SessionRecord.Link sum(SessionRecord.Link a, SessionRecord.Link b, String kind) {
    return new SessionRecord.Link(
        kind,
        a.connectedS() + b.connectedS(),
        a.weakS() + b.weakS(),
        a.rttSum() + b.rttSum(),
        a.rttSamples() + b.rttSamples(),
        max(a.rttMax(), b.rttMax()),
        a.bitrateSum() + b.bitrateSum(),
        a.bitrateSamples() + b.bitrateSamples(),
        max(a.bitrateMax(), b.bitrateMax()),
        a.naks() + b.naks(),
        a.txBytes() + b.txBytes());
  }

  private static Double max(Double a, Double b) {
    if (a == null) {
      return b;
    }
    return b == null ? a : Math.max(a, b);
  }

  private static long orZero(Number value) {
    return value == null ? 0 : value.longValue();
  }
}
