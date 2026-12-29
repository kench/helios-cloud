package tv.kenley.helios.cloud.metrics;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.framework.model.ValidationException;
import software.amazon.smithy.java.json.JsonCodec;
import software.amazon.smithy.model.shapes.ShapeType;
import tv.kenley.helios.cloud.common.RestJson;
import tv.kenley.helios.cloud.events.model.LinkCountRange;
import tv.kenley.helios.cloud.events.model.LinkMetrics;
import tv.kenley.helios.cloud.events.model.MetricRange;
import tv.kenley.helios.cloud.events.model.MetricsTransport;
import tv.kenley.helios.cloud.events.model.StreamMetricsInput;

/**
 * One {@code stream.metrics} message as the IoT rule puts it on the queue (LLD 15, sections 4.3 and
 * 5.1): Helios's envelope {@code {v, id, ts, thing, module, type, payload}} with the rule's {@code
 * topic_thing} (from the device's own topic, which its policy ties to its certificate) and {@code
 * received_at} (epoch ms) added.
 *
 * <p>{@link #parse} checks it against the contract (helios-contract's {@code StreamMetricsEvent}
 * and {@code test-vectors/stream-events-v1.json}): the envelope, the payload's shape and ranges,
 * that each range has {@code min <= avg <= max}, that no link is listed twice, and the 5 KB budget.
 * Unknown members are ignored (the model lets new optional ones be added within {@code v} 1) and
 * aren't stored, except that a link carrying an address is refused: links are named by interface,
 * never by address (the end-user network privacy rule).
 *
 * @param thing the device's thing name, from its topic
 * @param receivedAt when AWS IoT received it
 * @param event the payload
 * @param payloadJson the payload as JSON, as modelled: without unknown members
 */
record MetricsEvent(
    String thing, Instant receivedAt, StreamMetricsInput event, String payloadJson) {
  /** The AWS IoT message budget the device keeps to: one 5 KB billing step (section 4.3). */
  static final int MAX_MESSAGE_BYTES = 5 * 1024;

  private static final Pattern ULID = Pattern.compile("^[0-9A-HJKMNP-TV-Z]{26}$");
  private static final Pattern THING = Pattern.compile("^[a-zA-Z0-9:_-]{1,128}$");

  /** Link members that would carry an address: never accepted, never stored. */
  private static final Set<String> ADDRESS_MEMBERS = Set.of("ip", "addr", "address");

  /** Members of the rule's message that aren't the device's. */
  private static final Set<String> RULE_MEMBERS = Set.of("topic_thing", "received_at");

  /** As restJson1 bodies: member names as modelled, timestamps per their traits. */
  private static final JsonCodec CODEC =
      JsonCodec.builder().useJsonName(true).useTimestampFormat(true).build();

  /** A message that isn't a valid {@code stream.metrics} event: logged and dropped. */
  static final class InvalidEventException extends RuntimeException {
    InvalidEventException(String message) {
      super(message);
    }
  }

  /**
   * Parses and validates {@code body}, an SQS message from the rule.
   *
   * @throws InvalidEventException if it isn't a valid {@code stream.metrics} event
   */
  static MetricsEvent parse(String body) {
    Document message;
    try {
      message = CODEC.createDeserializer(body.getBytes(StandardCharsets.UTF_8)).readDocument();
    } catch (RuntimeException e) {
      throw new InvalidEventException("not JSON");
    }
    require(isMap(message), "not a JSON object");
    Map<String, Document> members = message.asStringMap();
    String topicThing = string(members, "topic_thing");
    require(topicThing != null && THING.matcher(topicThing).matches(), "no topic thing");
    Document received = members.get("received_at");
    require(received != null && isNumber(received), "no received_at");
    final Instant receivedAt = Instant.ofEpochMilli(received.asNumber().longValue());

    Document version = members.get("v");
    require(
        version != null && isNumber(version) && version.asNumber().doubleValue() == 1,
        "unknown envelope version");
    // A command's ID on a response; Helios sends null on an event (helios-contract v0.20.1).
    Document correlation = members.get("correlation_id");
    // A JSON null reads as no document.
    require(correlation == null, "an event has no correlation_id");
    String id = string(members, "id");
    require(id != null && ULID.matcher(id).matches(), "bad message id");
    String ts = string(members, "ts");
    require(ts != null && isTime(ts), "bad ts");
    String thing = string(members, "thing");
    require(thing != null && THING.matcher(thing).matches(), "bad thing");
    require(thing.equals(topicThing), "the envelope's thing isn't the topic's");
    require("stream".equals(string(members, "module")), "module isn't stream");
    require("stream.metrics".equals(string(members, "type")), "not stream.metrics");
    Document payload = members.get("payload");
    require(payload != null && isMap(payload), "no payload");

    // The message as the device sent it, without the rule's members.
    Map<String, Document> sent = new LinkedHashMap<>(members);
    sent.keySet().removeAll(RULE_MEMBERS);
    int size = CODEC.serializeToString(Document.of(sent)).getBytes(StandardCharsets.UTF_8).length;
    require(size <= MAX_MESSAGE_BYTES, size + " bytes, over the 5 KB budget");

    for (Document link : links(payload)) {
      for (String name : ADDRESS_MEMBERS) {
        require(!link.asStringMap().containsKey(name), "a link carries an address");
      }
    }

    StreamMetricsInput event;
    try {
      event =
          RestJson.decode(
              CODEC.serializeToString(payload).getBytes(StandardCharsets.UTF_8),
              StreamMetricsInput.builder());
    } catch (ValidationException e) {
      throw new InvalidEventException(e.getMessage());
    }
    check(event);
    return new MetricsEvent(topicThing, receivedAt, event, CODEC.serializeToString(event));
  }

  /** What the model can't say: ranges in order, known transports, links listed once. */
  private static void check(StreamMetricsInput event) {
    require(
        !(event.getOutput().getTransport() instanceof MetricsTransport.$Unknown),
        "unknown transport");
    ordered("source_kbps", event.getSourceKbps());
    if (event.getEncoder() != null) {
      ordered("encoder.fps", event.getEncoder().getFps());
      ordered("encoder.bitrate_kbps", event.getEncoder().getBitrateKbps());
      ordered("encoder.speed", event.getEncoder().getSpeed());
    }
    LinkCountRange active = event.getOutput().getActiveLinks();
    require(active == null || active.getMin() <= active.getMax(), "active_links min over max");
    Set<String> interfaces = new HashSet<>();
    for (LinkMetrics link : event.getOutput().getLinks()) {
      require(interfaces.add(link.getInterface()), "a link is listed twice");
      for (MetricRange range :
          new MetricRange[] {
            link.getRttMs(),
            link.getBitrateKbps(),
            link.getWindow(),
            link.getInFlight(),
            link.getCcLossPermille()
          }) {
        ordered("link " + link.getInterface(), range);
      }
    }
  }

  private static void ordered(String name, MetricRange range) {
    require(
        range == null || (range.getMin() <= range.getAvg() && range.getAvg() <= range.getMax()),
        name + " isn't min <= avg <= max");
  }

  private static List<Document> links(Document payload) {
    Document output = payload.asStringMap().get("output");
    if (output == null || !isMap(output)) {
      return List.of();
    }
    Document links = output.asStringMap().get("links");
    if (links == null || links.type() != ShapeType.LIST) {
      return List.of();
    }
    return links.asList().stream().filter(link -> link != null && isMap(link)).toList();
  }

  private static void require(boolean condition, String why) {
    if (!condition) {
      throw new InvalidEventException(why);
    }
  }

  private static String string(Map<String, Document> members, String name) {
    Document value = members.get(name);
    return value != null && value.type() == ShapeType.STRING ? value.asString() : null;
  }

  private static boolean isTime(String text) {
    try {
      Instant.parse(text);
      return true;
    } catch (DateTimeParseException e) {
      return false;
    }
  }

  private static boolean isMap(Document document) {
    return switch (document.type()) {
      case MAP, STRUCTURE -> true;
      default -> false;
    };
  }

  private static boolean isNumber(Document document) {
    return switch (document.type()) {
      case BYTE, SHORT, INTEGER, LONG, FLOAT, DOUBLE, BIG_INTEGER, BIG_DECIMAL -> true;
      default -> false;
    };
  }
}
