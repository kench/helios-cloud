package tv.kenley.helios.cloud.common;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * The layout of the {@code helios-location-history} table (LLD 17, section 3): the location-history
 * Lambda writes it, the Control API reads it, and the admin API's DeleteDevice purges a device's
 * items.
 *
 * <p>One item per fix: {@code pk} {@code DEVICE#<device>}, {@code sk} {@code T#<fix time>} with the
 * time in UTC to the millisecond, always with three digits ({@link #sortKey}), so items sort by
 * time. The same fix reported twice has the same key, so it's stored once. Each carries {@code
 * expires_at} (epoch seconds) for DynamoDB's TTL, {@link #RETENTION} after AWS IoT received it.
 *
 * <p>Since LLD 18 each fix also has a {@link #SOURCE}: {@code gps} (with the device's {@link
 * #QUALITY} when it judged it) or {@code network}, a position the geolocation Lambda found from the
 * device's Wi-Fi and Bluetooth scan (mode {@code 2d}, the provider's accuracy as {@link
 * #HORIZONTAL_ERROR_M}). Rows from before have no source and are GPS. The device's latest lookup,
 * found or not, is one more item under its partition key: {@link #NETWORK_LATEST}, which sorts
 * before every {@code T#} key, so time-range queries never see it.
 *
 * <p>These are exact positions (LLD 10): never log an item's coordinates.
 */
public final class LocationHistoryTable {
  /** The partition key. */
  public static final String PK = "pk";

  /** The sort key. */
  public static final String SK = "sk";

  /** The TTL attribute: epoch seconds. */
  public static final String EXPIRES_AT = "expires_at";

  /** How long a fix is kept, from when it was received (owner, 2026-12-31). */
  public static final Duration RETENTION = Duration.ofDays(30);

  /** The device's ID. */
  public static final String DEVICE = "device_id";

  /** The fix's mode: {@code 2d} or {@code 3d}. */
  public static final String MODE = "mode";

  /** The fix's time, RFC 3339 (the receiver's, or {@link #RECEIVED_AT} when it gave none). */
  public static final String TIME = "time";

  /** Degrees north (WGS 84). */
  public static final String LATITUDE = "latitude";

  /** Degrees east (WGS 84). */
  public static final String LONGITUDE = "longitude";

  /** Metres above mean sea level. */
  public static final String ALTITUDE_M = "altitude_m";

  /** Speed over ground, metres per second. */
  public static final String SPEED_MPS = "speed_mps";

  /** Course over ground, degrees from true north. */
  public static final String TRACK_DEG = "track_deg";

  /** Vertical speed, metres per second. */
  public static final String CLIMB_MPS = "climb_mps";

  /** Estimated horizontal error, metres. */
  public static final String HORIZONTAL_ERROR_M = "horizontal_error_m";

  /** Estimated vertical error, metres. */
  public static final String VERTICAL_ERROR_M = "vertical_error_m";

  /** Satellites used in the fix. */
  public static final String SATELLITES_USED = "satellites_used";

  /** When AWS IoT received the report, RFC 3339 (for a network position: the scan's time). */
  public static final String RECEIVED_AT = "received_at";

  /** Where the position came from: {@link #SOURCE_GPS} or {@link #SOURCE_NETWORK}. */
  public static final String SOURCE = "source";

  /** A GPS fix. */
  public static final String SOURCE_GPS = "gps";

  /** A network position (LLD 18). */
  public static final String SOURCE_NETWORK = "network";

  /** A GPS fix's quality, as the device judged it: {@code good} or {@code poor}. */
  public static final String QUALITY = "quality";

  /** Who answered a network lookup, such as {@code beacondb}. */
  public static final String PROVIDER = "provider";

  /** The sort key of a device's latest network lookup. */
  public static final String NETWORK_LATEST = "NETWORK#LATEST";

  /** The latest lookup's result: {@code found} or {@code not_found}. */
  public static final String RESULT = "result";

  /** When the device scanned, RFC 3339. */
  public static final String SCANNED_AT = "scanned_at";

  /** How many Wi-Fi access points the scan had. */
  public static final String WIFI_ACCESS_POINTS = "wifi_access_points";

  /** How many Bluetooth beacons the scan had. */
  public static final String BLUETOOTH_BEACONS = "bluetooth_beacons";

  /** A digest of the scan's addresses, to reuse a recent answer for the same set. */
  public static final String SCAN_DIGEST = "scan_digest";

  /** When the provider was last asked, RFC 3339. */
  public static final String LOOKED_UP_AT = "looked_up_at";

  private static final String DEVICE_PREFIX = "DEVICE#";
  private static final String TIME_PREFIX = "T#";

  private static final DateTimeFormatter SORTABLE =
      DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  private LocationHistoryTable() {}

  /** The partition key of a device's fixes. */
  public static String deviceKey(String deviceId) {
    return DEVICE_PREFIX + deviceId;
  }

  /**
   * A fix's sort key: {@code T#} and its time in UTC, as {@code 2026-12-31T20:15:42.000Z}. Years
   * outside 0000 to 9999 aren't sortable and are refused.
   */
  public static String sortKey(Instant time) {
    if (time.isBefore(Instant.parse("0000-01-01T00:00:00Z"))
        || !time.isBefore(Instant.parse("+10000-01-01T00:00:00Z"))) {
      throw new IllegalArgumentException("time out of range: " + time);
    }
    return TIME_PREFIX + SORTABLE.format(time);
  }
}
