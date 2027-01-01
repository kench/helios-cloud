package tv.kenley.helios.cloud.geolocation;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.framework.model.ValidationException;
import software.amazon.smithy.java.json.JsonCodec;
import software.amazon.smithy.model.shapes.ShapeType;
import tv.kenley.helios.cloud.common.RestJson;
import tv.kenley.helios.cloud.events.model.NetworkScanInput;
import tv.kenley.helios.cloud.events.model.WifiAccessPoint;

/**
 * One {@code gps.network_scan} message as the IoT rule puts it on the queue (LLD 18, section 5.2):
 * Helios's envelope {@code {v, id, ts, thing, module, type, payload}} with the rule's {@code
 * topic_thing} (from the device's own topic, which its policy ties to its certificate) and {@code
 * received_at} (epoch ms) added.
 *
 * <p>{@link #parse} checks it against the contract (helios-contract's {@code NetworkScanEvent} and
 * {@code test-vectors/gps-events-v1.json}): the envelope, the payload's shape and ranges, at most
 * 20 of each kind, no address twice, strongest first, no locally administered Wi-Fi address, and
 * the 5 KB budget. Unknown payload members are refused: a scan must never carry a network's name.
 *
 * <p>A scan locates the device as precisely as a fix: nothing here logs an address.
 *
 * @param thing the device's thing name, from its topic
 * @param receivedAt when AWS IoT received it
 * @param scan the payload
 */
record ScanEvent(String thing, Instant receivedAt, NetworkScanInput scan) {
  /** The AWS IoT message budget the device keeps to (as for stream.metrics). */
  static final int MAX_MESSAGE_BYTES = 5 * 1024;

  /** The most entries of each kind a scan has. */
  static final int MAX_ENTRIES = 20;

  private static final Pattern ULID = Pattern.compile("^[0-9A-HJKMNP-TV-Z]{26}$");
  private static final Pattern THING = Pattern.compile("^[a-zA-Z0-9:_-]{1,128}$");

  /** Members of the rule's message that aren't the device's. */
  private static final Set<String> RULE_MEMBERS = Set.of("topic_thing", "received_at");

  private static final Set<String> SCAN_MEMBERS = Set.of("scanned_at", "wifi", "bluetooth");
  private static final Set<String> WIFI_MEMBERS =
      Set.of("bssid", "signal_dbm", "frequency_mhz", "channel");
  private static final Set<String> BLUETOOTH_MEMBERS = Set.of("address", "signal_dbm");

  /** As restJson1 bodies: member names as modelled, timestamps per their traits. */
  private static final JsonCodec CODEC =
      JsonCodec.builder().useJsonName(true).useTimestampFormat(true).build();

  /** A message that isn't a valid {@code gps.network_scan} event: logged and dropped. */
  static final class InvalidScanException extends RuntimeException {
    InvalidScanException(String message) {
      super(message);
    }
  }

  /**
   * Parses and validates {@code body}, an SQS message from the rule.
   *
   * @throws InvalidScanException if it isn't a valid {@code gps.network_scan} event
   */
  static ScanEvent parse(String body) {
    Document message;
    try {
      message = CODEC.createDeserializer(body.getBytes(StandardCharsets.UTF_8)).readDocument();
    } catch (RuntimeException e) {
      throw new InvalidScanException("not JSON");
    }
    require(message != null && isMap(message), "not a JSON object");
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
    // A JSON null reads as no document.
    require(members.get("correlation_id") == null, "an event has no correlation_id");
    String id = string(members, "id");
    require(id != null && ULID.matcher(id).matches(), "bad message id");
    String ts = string(members, "ts");
    require(ts != null && isTime(ts), "bad ts");
    String thing = string(members, "thing");
    require(thing != null && THING.matcher(thing).matches(), "bad thing");
    require(thing.equals(topicThing), "the envelope's thing isn't the topic's");
    require("gps".equals(string(members, "module")), "module isn't gps");
    require("gps.network_scan".equals(string(members, "type")), "not gps.network_scan");
    Document payload = members.get("payload");
    require(payload != null && isMap(payload), "no payload");

    Map<String, Document> sent = new LinkedHashMap<>(members);
    sent.keySet().removeAll(RULE_MEMBERS);
    int size = CODEC.serializeToString(Document.of(sent)).getBytes(StandardCharsets.UTF_8).length;
    require(size <= MAX_MESSAGE_BYTES, size + " bytes, over the 5 KB budget");

    known(payload, SCAN_MEMBERS, "the scan");
    entries(payload, "wifi").forEach(entry -> known(entry, WIFI_MEMBERS, "an access point"));
    entries(payload, "bluetooth").forEach(entry -> known(entry, BLUETOOTH_MEMBERS, "a beacon"));
    require(payload.asStringMap().get("scanned_at") != null, "no scanned_at");
    String scannedAt = string(payload.asStringMap(), "scanned_at");
    require(scannedAt != null && scannedAt.endsWith("Z"), "scanned_at isn't a UTC time");

    NetworkScanInput scan;
    try {
      scan =
          RestJson.decode(
              CODEC.serializeToString(payload).getBytes(StandardCharsets.UTF_8),
              NetworkScanInput.builder());
    } catch (ValidationException e) {
      throw new InvalidScanException(e.getMessage());
    }
    check(scan);
    return new ScanEvent(topicThing, receivedAt, scan);
  }

  /** What the model can't say: limits, no address twice, strongest first, fixed addresses. */
  private static void check(NetworkScanInput scan) {
    listed("wifi", scan.getWifi(), WifiAccessPoint::getBssid, WifiAccessPoint::getSignalDbm);
    listed(
        "bluetooth",
        scan.getBluetooth(),
        beacon -> beacon.getAddress(),
        beacon -> beacon.getSignalDbm());
    for (WifiAccessPoint point : scan.getWifi()) {
      // A locally administered address (hotspots, extra networks) isn't fixed.
      require(
          (Integer.parseInt(point.getBssid().substring(0, 2), 16) & 0x02) == 0,
          "a locally administered access point");
    }
  }

  private static <T> void listed(
      String name, List<T> entries, Function<T, String> address, ToIntFunction<T> signal) {
    require(entries.size() <= MAX_ENTRIES, name + ": over " + MAX_ENTRIES + " entries");
    Set<String> seen = new HashSet<>();
    Integer previous = null;
    for (T entry : entries) {
      require(seen.add(address.apply(entry)), name + ": an address is listed twice");
      int strength = signal.applyAsInt(entry);
      require(previous == null || strength <= previous, name + ": not strongest first");
      previous = strength;
    }
  }

  private static void known(Document value, Set<String> allowed, String what) {
    require(isMap(value), what + " isn't an object");
    for (String member : value.asStringMap().keySet()) {
      require(allowed.contains(member), what + " has an unknown member");
    }
  }

  private static List<Document> entries(Document payload, String name) {
    Document list = payload.asStringMap().get(name);
    if (list == null || list.type() != ShapeType.LIST) {
      return List.of();
    }
    return list.asList().stream().filter(entry -> entry != null).toList();
  }

  private static void require(boolean condition, String why) {
    if (!condition) {
      throw new InvalidScanException(why);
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
