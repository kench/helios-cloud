package tv.kenley.helios.cloud.control;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tv.kenley.helios.cloud.control.model.MetricsOutputState;
import tv.kenley.helios.cloud.control.model.MetricsWindowEntry;
import tv.kenley.helios.cloud.control.model.WindowEncoder;
import tv.kenley.helios.cloud.control.model.WindowLink;
import tv.kenley.helios.cloud.control.model.WindowLinkCount;
import tv.kenley.helios.cloud.control.model.WindowRange;
import tv.kenley.helios.cloud.events.model.EncoderMetrics;
import tv.kenley.helios.cloud.events.model.LinkCountRange;
import tv.kenley.helios.cloud.events.model.LinkMetrics;
import tv.kenley.helios.cloud.events.model.MetricRange;
import tv.kenley.helios.cloud.events.model.StreamMetricsInput;

/**
 * One or more consecutive windows merged into a {@code MetricsWindowEntry} (LLD 15, section 7.1):
 * ranges merge to the lowest minimum, the highest maximum and the average weighted by samples;
 * counts are added; what describes the end of a window (state, latency, link count, Wi-Fi signal,
 * shaping rate, encoder kind) is the last window's. A window on its own comes out as sent.
 */
final class WindowBucket {
  private final long seq;
  private final Instant start;
  private int windows;
  private long durationMs;
  private int samples;
  private boolean isFinal;
  private Encoder encoder;
  private Range sourceKbps;
  private MetricsOutputState state;
  private Integer negotiatedLatencyMs;
  private Integer activeMin;
  private Integer activeMax;
  private Integer totalLinks;
  private final Map<String, Link> links = new LinkedHashMap<>();

  /** A bucket that starts with {@code first}. */
  WindowBucket(StreamMetricsInput first) {
    this.seq = first.getSeq();
    this.start = first.getWindow().getStart();
    add(first);
  }

  /** Adds the next window, in seq order. */
  void add(StreamMetricsInput window) {
    windows++;
    durationMs += window.getWindow().getDurationMs();
    int weight = window.getWindow().getSamples();
    samples += weight;
    if (window.isFinal()) {
      isFinal = true;
    }
    EncoderMetrics e = window.getEncoder();
    if (e != null) {
      if (encoder == null) {
        encoder = new Encoder();
      }
      encoder.kind = e.getKind();
      encoder.fps = Range.add(encoder.fps, e.getFps(), weight);
      encoder.bitrate = Range.add(encoder.bitrate, e.getBitrateKbps(), weight);
      encoder.speed = Range.add(encoder.speed, e.getSpeed(), weight);
      encoder.dropFrames = sum(encoder.dropFrames, e.getDropFrames());
      encoder.dupFrames = sum(encoder.dupFrames, e.getDupFrames());
    }
    sourceKbps = Range.add(sourceKbps, window.getSourceKbps(), weight);
    var output = window.getOutput();
    state = MetricsOutputState.from(output.getState().getValue());
    if (output.getNegotiatedLatencyMs() != null) {
      negotiatedLatencyMs = output.getNegotiatedLatencyMs();
    }
    LinkCountRange active = output.getActiveLinks();
    if (active != null) {
      activeMin = activeMin == null ? active.getMin() : Math.min(activeMin, active.getMin());
      activeMax = activeMax == null ? active.getMax() : Math.max(activeMax, active.getMax());
    }
    if (output.getTotalLinks() != null) {
      totalLinks = output.getTotalLinks();
    }
    for (LinkMetrics l : output.getLinks()) {
      links.computeIfAbsent(l.getInterface(), name -> new Link()).add(l, weight);
    }
  }

  /** The bucket as the API returns it. */
  MetricsWindowEntry entry() {
    MetricsWindowEntry.Builder entry =
        MetricsWindowEntry.builder()
            .seq(seq)
            .windows(windows)
            .start(start)
            .durationMs(durationMs)
            .samples(samples)
            .finalMember(isFinal)
            .state(state)
            .negotiatedLatencyMs(negotiatedLatencyMs)
            .totalLinks(totalLinks)
            .sourceKbps(Range.entry(sourceKbps));
    if (encoder != null) {
      entry.encoder(
          WindowEncoder.builder()
              .kind(encoder.kind)
              .fps(Range.entry(encoder.fps))
              .bitrateKbps(Range.entry(encoder.bitrate))
              .speed(Range.entry(encoder.speed))
              .dropFrames(encoder.dropFrames)
              .dupFrames(encoder.dupFrames)
              .build());
    }
    if (activeMin != null) {
      entry.activeLinks(WindowLinkCount.builder().min(activeMin).max(activeMax).build());
    }
    List<WindowLink> out = new ArrayList<>();
    links.forEach((name, link) -> out.add(link.entry(name)));
    return entry.links(out).build();
  }

  private static Long sum(Long total, Long value) {
    if (value == null) {
      return total;
    }
    return total == null ? value : total + value;
  }

  private static Integer sum(Integer total, Integer value) {
    if (value == null) {
      return total;
    }
    return total == null ? value : total + value;
  }

  private static final class Encoder {
    String kind;
    Range fps;
    Range bitrate;
    Range speed;
    Long dropFrames;
    Long dupFrames;
  }

  /** A range being merged: min, max, and the average's weighted sum. */
  private static final class Range {
    double min;
    double max;
    double weightedSum;
    long weight;
    double plainSum;
    long count;

    static Range add(Range range, MetricRange value, int samples) {
      if (value == null) {
        return range;
      }
      Range merged = range;
      if (merged == null) {
        merged = new Range();
        merged.min = value.getMin();
        merged.max = value.getMax();
      }
      merged.min = Math.min(merged.min, value.getMin());
      merged.max = Math.max(merged.max, value.getMax());
      merged.weightedSum += value.getAvg() * samples;
      merged.weight += samples;
      merged.plainSum += value.getAvg();
      merged.count++;
      return merged;
    }

    static WindowRange entry(Range range) {
      if (range == null) {
        return null;
      }
      // Windows without samples carry no weight; if none had any, a plain average.
      double avg =
          range.weight > 0 ? range.weightedSum / range.weight : range.plainSum / range.count;
      return WindowRange.builder().min(range.min).avg(avg).max(range.max).build();
    }
  }

  private static final class Link {
    String kind;
    int connectedSeconds;
    Integer weakSeconds;
    Integer timedOut;
    Range rtt;
    Integer rttMinMs;
    Range bitrate;
    Range window;
    Range inFlight;
    Long naks;
    Range ccLoss;
    Long txBytes;
    Long txDropped;
    boolean reset;
    Integer wifiSignalDbm;
    Integer shapingRateKbps;

    void add(LinkMetrics link, int samples) {
      kind = link.getKind();
      connectedSeconds += link.getConnectedS();
      weakSeconds = sum(weakSeconds, link.getWeakS());
      timedOut = sum(timedOut, link.getTimedOut());
      rtt = Range.add(rtt, link.getRttMs(), samples);
      if (link.getRttMinMs() != null) {
        rttMinMs = rttMinMs == null ? link.getRttMinMs() : Math.min(rttMinMs, link.getRttMinMs());
      }
      bitrate = Range.add(bitrate, link.getBitrateKbps(), samples);
      window = Range.add(window, link.getWindow(), samples);
      inFlight = Range.add(inFlight, link.getInFlight(), samples);
      naks = sum(naks, link.getNaks());
      ccLoss = Range.add(ccLoss, link.getCcLossPermille(), samples);
      txBytes = sum(txBytes, link.getTxBytes());
      txDropped = sum(txDropped, link.getTxDropped());
      reset |= link.isReset();
      if (link.getWifiSignalDbm() != null) {
        wifiSignalDbm = link.getWifiSignalDbm();
      }
      if (link.getShapingRateKbps() != null) {
        shapingRateKbps = link.getShapingRateKbps();
      }
    }

    WindowLink entry(String name) {
      return WindowLink.builder()
          .interfaceMember(name)
          .kind(kind)
          .connectedSeconds(connectedSeconds)
          .weakSeconds(weakSeconds)
          .timedOut(timedOut)
          .rttMs(Range.entry(rtt))
          .rttMinMs(rttMinMs)
          .bitrateKbps(Range.entry(bitrate))
          .window(Range.entry(window))
          .inFlight(Range.entry(inFlight))
          .naks(naks)
          .ccLossPermille(Range.entry(ccLoss))
          .txBytes(txBytes)
          .txDropped(txDropped)
          .reset(reset)
          .wifiSignalDbm(wifiSignalDbm)
          .shapingRateKbps(shapingRateKbps)
          .build();
    }
  }
}
