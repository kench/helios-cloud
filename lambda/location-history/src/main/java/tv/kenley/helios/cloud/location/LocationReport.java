package tv.kenley.helios.cloud.location;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.json.JsonCodec;
import software.amazon.smithy.model.shapes.ShapeType;
import tv.kenley.helios.cloud.common.LocationHistoryTable;

/**
 * One fix as the IoT rule puts it on the queue (LLD 17, section 2): the {@code fix} and the
 * satellites used from an accepted {@code gps} shadow update (LLD 10, section 5), with the rule's
 * {@code topic_thing} (from the shadow's topic: a device may only update its own shadows) and
 * {@code received_at} (epoch ms).
 *
 * <p>{@link #parse} keeps a 2D or 3D fix with a latitude and longitude in range. Optional figures
 * that aren't finite numbers are left out rather than dropping the fix. A fix with no time, or one
 * that can't be read, takes {@code received_at}.
 *
 * @param thing the device's thing name, from its topic
 * @param receivedAt when AWS IoT received the update
 * @param mode {@code 2d} or {@code 3d}
 * @param time the fix's time
 * @param latitude degrees north
 * @param longitude degrees east
 * @param figures the other figures, by their {@link LocationHistoryTable} attribute
 * @param satellitesUsed satellites used in the fix, or null
 * @param quality the fix's quality as the device judged it ({@code good} or {@code poor}), or null
 *     when it didn't (Helios before LLD 18) or sent something else
 */
record LocationReport(
    String thing,
    Instant receivedAt,
    String mode,
    Instant time,
    double latitude,
    double longitude,
    Map<String, Double> figures,
    Integer satellitesUsed,
    String quality) {
  private static final Pattern THING = Pattern.compile("^[a-zA-Z0-9:_-]{1,128}$");

  /** The fix's optional figures: the shadow's name to the table's attribute. */
  private static final Map<String, String> FIGURES = figureNames();

  private static final JsonCodec CODEC = JsonCodec.builder().build();

  /** A message that isn't a fix to keep: logged and dropped. */
  static final class InvalidReportException extends RuntimeException {
    InvalidReportException(String message) {
      super(message);
    }
  }

  LocationReport {
    figures = Map.copyOf(figures);
  }

  private static Map<String, String> figureNames() {
    Map<String, String> names = new LinkedHashMap<>();
    names.put("alt_msl_m", LocationHistoryTable.ALTITUDE_M);
    names.put("speed_mps", LocationHistoryTable.SPEED_MPS);
    names.put("track_deg", LocationHistoryTable.TRACK_DEG);
    names.put("climb_mps", LocationHistoryTable.CLIMB_MPS);
    names.put("eph_m", LocationHistoryTable.HORIZONTAL_ERROR_M);
    names.put("epv_m", LocationHistoryTable.VERTICAL_ERROR_M);
    return Map.copyOf(names);
  }

  /**
   * Parses {@code body}, an SQS message from the rule.
   *
   * @throws InvalidReportException if it isn't a fix to keep
   */
  static LocationReport parse(String body) {
    Document message;
    try {
      message = CODEC.createDeserializer(body.getBytes(StandardCharsets.UTF_8)).readDocument();
    } catch (RuntimeException e) {
      throw new InvalidReportException("not JSON");
    }
    require(message != null && isMap(message), "not a JSON object");
    Map<String, Document> members = message.asStringMap();
    String thing = string(members.get("topic_thing"));
    require(thing != null && THING.matcher(thing).matches(), "no topic thing");
    Document received = members.get("received_at");
    require(received != null && isNumber(received), "no received_at");
    final Instant receivedAt = Instant.ofEpochMilli(received.asNumber().longValue());

    Document fixDocument = members.get("fix");
    require(fixDocument != null && isMap(fixDocument), "no fix");
    Map<String, Document> fix = fixDocument.asStringMap();
    String mode = string(fix.get("mode"));
    require("2d".equals(mode) || "3d".equals(mode), "not a 2d or 3d fix");
    Double latitude = finite(fix.get("lat"));
    Double longitude = finite(fix.get("lon"));
    require(
        latitude != null && latitude >= -90 && latitude <= 90, "no latitude between -90 and 90");
    require(
        longitude != null && longitude >= -180 && longitude <= 180,
        "no longitude between -180 and 180");

    Map<String, Double> figures = new LinkedHashMap<>();
    FIGURES.forEach((name, attribute) -> {
      Double value = finite(fix.get(name));
      if (value != null) {
        figures.put(attribute, value);
      }
    });

    Document satellites = members.get("satellites_used");
    Integer used = null;
    if (satellites != null && isNumber(satellites)) {
      double count = satellites.asNumber().doubleValue();
      if (count >= 0 && count <= 1024 && count == Math.rint(count)) {
        used = (int) count;
      }
    }
    return new LocationReport(
        thing,
        receivedAt,
        mode,
        time(fix.get("time"), receivedAt),
        latitude,
        longitude,
        figures,
        used,
        quality(string(fix.get("quality"))));
  }

  private static String quality(String value) {
    return "good".equals(value) || "poor".equals(value) ? value : null;
  }

  /** The fix's time, or {@code receivedAt} when it has none that can be read and sorted. */
  private static Instant time(Document value, Instant receivedAt) {
    String text = string(value);
    if (text == null) {
      return receivedAt;
    }
    try {
      Instant time = Instant.parse(text);
      LocationHistoryTable.sortKey(time);
      return time;
    } catch (DateTimeParseException | IllegalArgumentException e) {
      return receivedAt;
    }
  }

  private static void require(boolean condition, String why) {
    if (!condition) {
      throw new InvalidReportException(why);
    }
  }

  private static String string(Document value) {
    return value != null && value.type() == ShapeType.STRING ? value.asString() : null;
  }

  private static Double finite(Document value) {
    if (value == null || !isNumber(value)) {
      return null;
    }
    double number = value.asNumber().doubleValue();
    return Double.isFinite(number) ? number : null;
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
