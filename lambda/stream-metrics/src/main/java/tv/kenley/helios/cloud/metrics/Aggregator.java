package tv.kenley.helios.cloud.metrics;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import tv.kenley.helios.cloud.common.DeviceLookup;
import tv.kenley.helios.cloud.common.Json;
import tv.kenley.helios.cloud.common.StreamMetricsTable;

/**
 * Handles one queued {@code stream.metrics} message (LLD 15, section 5.3): validates it, finds its
 * device, and stores the window and its session's summary once. A message that can never be stored
 * (invalid, from a thing that isn't a registered device, or older than the windows are kept) is
 * logged and dropped; only a failure that a retry can fix throws.
 */
final class Aggregator {
  /** What became of a message. */
  enum Result {
    STORED,
    DUPLICATE,
    DROPPED
  }

  private final DeviceLookup devices;
  private final MetricsStore store;
  private final Consumer<String> log;
  private final Clock clock;

  Aggregator(DeviceLookup devices, MetricsStore store, Consumer<String> log, Clock clock) {
    this.devices = devices;
    this.store = store;
    this.log = log;
    this.clock = clock;
  }

  /** Handles {@code body}, one SQS message from the rule. */
  Result handle(String messageId, String body) {
    MetricsEvent event;
    try {
      event = MetricsEvent.parse(body);
    } catch (MetricsEvent.InvalidEventException e) {
      log.accept(line("dropped", messageId, null, null, e.getMessage()));
      return Result.DROPPED;
    }
    Instant start = event.event().getWindow().getStart();
    if (start.isBefore(clock.instant().minus(StreamMetricsTable.WINDOW_RETENTION))) {
      log.accept(line("dropped", messageId, event, null, "older than 14 days"));
      return Result.DROPPED;
    }
    Optional<String> deviceId = devices.deviceId(event.thing());
    if (deviceId.isEmpty()) {
      log.accept(line("dropped", messageId, event, null, "not a registered device"));
      return Result.DROPPED;
    }
    MetricsStore.Outcome outcome = store.store(deviceId.get(), event);
    if (outcome == MetricsStore.Outcome.DUPLICATE) {
      log.accept(line("duplicate", messageId, event, deviceId.get(), null));
      return Result.DUPLICATE;
    }
    log.accept(line("stored", messageId, event, deviceId.get(), null));
    return Result.STORED;
  }

  private static String line(
      String result, String messageId, MetricsEvent event, String deviceId, String reason) {
    List<String> fields = new ArrayList<>();
    fields.add(Json.field("type", "stream-metrics"));
    fields.add(Json.field("result", result));
    fields.add(Json.field("messageId", messageId));
    if (event != null) {
      fields.add(Json.field("thing", event.thing()));
      fields.add(Json.field("streamId", event.event().getStreamId()));
      fields.add(Json.field("sessionId", event.event().getSessionId()));
      fields.add("\"seq\":" + event.event().getSeq());
    }
    if (deviceId != null) {
      fields.add(Json.field("deviceId", deviceId));
    }
    if (reason != null) {
      fields.add(Json.field("reason", reason));
    }
    return "{" + String.join(",", fields) + "}";
  }
}
