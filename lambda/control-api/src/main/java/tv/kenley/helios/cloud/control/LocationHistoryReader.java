package tv.kenley.helios.cloud.control;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.smithy.java.framework.model.ValidationException;
import tv.kenley.helios.cloud.common.LocationHistoryTable;
import tv.kenley.helios.cloud.control.model.DeviceLocationRecord;
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.GpsFix;
import tv.kenley.helios.cloud.control.model.GpsFixMode;
import tv.kenley.helios.cloud.control.model.GpsFixQuality;
import tv.kenley.helios.cloud.control.model.ListDeviceLocationsInput;
import tv.kenley.helios.cloud.control.model.ListDeviceLocationsOutput;
import tv.kenley.helios.cloud.control.model.LocationSource;
import tv.kenley.helios.cloud.control.model.NetworkLocation;
import tv.kenley.helios.cloud.control.model.NetworkLocationResult;

/**
 * {@code ListDeviceLocations} (LLD 17, section 6): a device's past fixes, newest first, from the
 * {@code helios-location-history} table the location-history Lambda writes ({@link
 * LocationHistoryTable}). It works while the device is offline: nothing here asks it.
 *
 * <p>DynamoDB's TTL can take a day or two to delete an expired item, so items past {@code
 * expires_at} are filtered out here. These are exact positions: nothing here logs them.
 *
 * <p>It also reads the device's latest network lookup (LLD 18), GetDeviceLocation's {@code
 * networkLocation}: the {@link LocationHistoryTable#NETWORK_LATEST} item the geolocation Lambda
 * writes.
 */
final class LocationHistoryReader {
  /** Fixes on a page when the caller doesn't say. */
  static final int DEFAULT_RESULTS = 100;

  /**
   * The most queries one call makes. Expired items still in the table are read and filtered out, so
   * a page can need more than one; past this it ends early, with a {@code nextToken}.
   */
  static final int MAX_QUERIES = 10;

  private static final Instant FIRST_SORTABLE = Instant.parse("0000-01-01T00:00:00Z");
  private static final Instant LAST_SORTABLE = Instant.parse("9999-12-31T23:59:59.999Z");
  private static final String TIME_PREFIX = "T#";
  private static final Pattern SORT_TIME =
      Pattern.compile("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z$");

  private final DeviceDirectory devices;
  private final DynamoDbClient db;
  private final String table;
  private final Clock clock;

  LocationHistoryReader(DeviceDirectory devices, DynamoDbClient db, String table, Clock clock) {
    this.devices = devices;
    this.db = db;
    this.table = table;
    this.clock = clock;
  }

  /** The device's fixes from {@code startTime} (inclusive) to {@code endTime}, newest first. */
  ListDeviceLocationsOutput list(ListDeviceLocationsInput input) {
    final String deviceId = device(input.getDeviceId());
    Instant now = clock.instant();
    Instant start =
        input.getStartTime() != null
            ? input.getStartTime()
            : now.minus(LocationHistoryTable.RETENTION);
    Instant end = input.getEndTime() != null ? input.getEndTime() : now;
    if (!end.isAfter(start)) {
      throw invalid("endTime must be after startTime.");
    }
    final int pageSize = input.getMaxResults() == null ? DEFAULT_RESULTS : input.getMaxResults();
    // Keys are to the millisecond: the last one before end, and the first at or after start.
    Instant last = end.truncatedTo(ChronoUnit.MILLIS);
    if (last.equals(end)) {
      last = last.minusMillis(1);
    }
    Instant first = start.truncatedTo(ChronoUnit.MILLIS);
    if (first.isBefore(FIRST_SORTABLE)) {
      first = FIRST_SORTABLE;
    }
    if (last.isAfter(LAST_SORTABLE)) {
      last = LAST_SORTABLE;
    }
    if (last.isBefore(first)) {
      // The whole range is outside the years the table can hold.
      return ListDeviceLocationsOutput.builder().locations(List.of()).build();
    }
    String firstKey = LocationHistoryTable.sortKey(first);
    String lastKey = LocationHistoryTable.sortKey(last);
    String pk = LocationHistoryTable.deviceKey(deviceId);

    Map<String, AttributeValue> startKey = null;
    if (input.getNextToken() != null) {
      String after = tokenKey(input.getNextToken());
      if (after.compareTo(firstKey) < 0 || after.compareTo(lastKey) > 0) {
        throw invalid("nextToken is for another startTime or endTime.");
      }
      startKey =
          Map.of(
              LocationHistoryTable.PK,
              AttributeValue.fromS(pk),
              LocationHistoryTable.SK,
              AttributeValue.fromS(after));
    }

    List<DeviceLocationRecord> locations = new ArrayList<>();
    boolean more = true;
    int queries = 0;
    while (more && locations.size() < pageSize && queries < MAX_QUERIES) {
      QueryRequest.Builder query =
          QueryRequest.builder()
              .tableName(table)
              .keyConditionExpression("pk = :pk AND sk BETWEEN :first AND :last")
              .filterExpression("expires_at > :now")
              .expressionAttributeValues(
                  Map.of(
                      ":pk", AttributeValue.fromS(pk),
                      ":first", AttributeValue.fromS(firstKey),
                      ":last", AttributeValue.fromS(lastKey),
                      ":now", AttributeValue.fromN(Long.toString(now.getEpochSecond()))))
              // Keys sort by time: newest first.
              .scanIndexForward(false)
              .limit(pageSize - locations.size());
      if (startKey != null) {
        query.exclusiveStartKey(startKey);
      }
      QueryResponse response = db.query(query.build());
      queries++;
      for (Map<String, AttributeValue> item : response.items()) {
        record(item).ifPresent(locations::add);
      }
      startKey = response.hasLastEvaluatedKey() ? response.lastEvaluatedKey() : null;
      more = startKey != null && !startKey.isEmpty();
    }
    String next = more ? encode(startKey.get(LocationHistoryTable.SK).s()) : null;
    return ListDeviceLocationsOutput.builder().locations(locations).nextToken(next).build();
  }

  /**
   * An item as the API returns it, or empty if it lacks what a record needs. The location-history
   * Lambda always writes those, so that would be an item written some other way.
   */
  static Optional<DeviceLocationRecord> record(Map<String, AttributeValue> item) {
    Optional<GpsFixMode> mode =
        string(item, LocationHistoryTable.MODE)
            .flatMap(
                m -> GpsFixMode.values().stream().filter(k -> k.getValue().equals(m)).findFirst())
            .filter(m -> !m.equals(GpsFixMode.NONE));
    Optional<Instant> time =
        string(item, LocationHistoryTable.TIME).flatMap(LocationHistoryReader::instant);
    Optional<Double> latitude = number(item, LocationHistoryTable.LATITUDE);
    Optional<Double> longitude = number(item, LocationHistoryTable.LONGITUDE);
    Optional<Instant> receivedAt =
        string(item, LocationHistoryTable.RECEIVED_AT).flatMap(LocationHistoryReader::instant);
    if (mode.isEmpty() || latitude.isEmpty() || longitude.isEmpty() || receivedAt.isEmpty()) {
      return Optional.empty();
    }
    GpsFix.Builder fix =
        GpsFix.builder()
            .mode(mode.get())
            .time(time.orElse(receivedAt.get()))
            .latitude(latitude.get())
            .longitude(longitude.get());
    number(item, LocationHistoryTable.ALTITUDE_M).ifPresent(fix::altitudeM);
    number(item, LocationHistoryTable.SPEED_MPS).ifPresent(fix::speedMps);
    number(item, LocationHistoryTable.TRACK_DEG).ifPresent(fix::trackDeg);
    number(item, LocationHistoryTable.CLIMB_MPS).ifPresent(fix::climbMps);
    number(item, LocationHistoryTable.HORIZONTAL_ERROR_M).ifPresent(fix::horizontalErrorM);
    number(item, LocationHistoryTable.VERTICAL_ERROR_M).ifPresent(fix::verticalErrorM);
    string(item, LocationHistoryTable.QUALITY)
        .flatMap(
            q -> GpsFixQuality.values().stream().filter(k -> k.getValue().equals(q)).findFirst())
        .ifPresent(fix::quality);
    DeviceLocationRecord.Builder record =
        DeviceLocationRecord.builder().fix(fix.build()).receivedAt(receivedAt.get());
    string(item, LocationHistoryTable.SOURCE)
        .flatMap(
            s -> LocationSource.values().stream().filter(k -> k.getValue().equals(s)).findFirst())
        .ifPresent(record::source);
    number(item, LocationHistoryTable.SATELLITES_USED)
        .filter(n -> n >= 0 && n <= Integer.MAX_VALUE && n == Math.rint(n))
        .ifPresent(n -> record.satellitesUsed(n.intValue()));
    return Optional.of(record.build());
  }

  /**
   * The device's latest network lookup, if there's one that hasn't expired. {@code deviceId} is a
   * device the caller may read (GetDeviceLocation has checked it).
   */
  Optional<NetworkLocation> networkLocation(String deviceId) {
    Map<String, AttributeValue> item =
        db.getItem(
                GetItemRequest.builder()
                    .tableName(table)
                    .key(
                        Map.of(
                            LocationHistoryTable.PK,
                            AttributeValue.fromS(LocationHistoryTable.deviceKey(deviceId)),
                            LocationHistoryTable.SK,
                            AttributeValue.fromS(LocationHistoryTable.NETWORK_LATEST)))
                    .build())
            .item();
    if (item == null || item.isEmpty()) {
      return Optional.empty();
    }
    Optional<Double> expires = number(item, LocationHistoryTable.EXPIRES_AT);
    if (expires.isPresent() && expires.get() <= clock.instant().getEpochSecond()) {
      return Optional.empty();
    }
    return network(item);
  }

  /** A lookup item as the API returns it, or empty if it lacks what one needs. */
  static Optional<NetworkLocation> network(Map<String, AttributeValue> item) {
    Optional<NetworkLocationResult> result =
        string(item, LocationHistoryTable.RESULT)
            .flatMap(r ->
                NetworkLocationResult.values().stream()
                    .filter(k -> k.getValue().equals(r))
                    .findFirst());
    Optional<Instant> scannedAt =
        string(item, LocationHistoryTable.SCANNED_AT).flatMap(LocationHistoryReader::instant);
    Optional<String> provider = string(item, LocationHistoryTable.PROVIDER);
    if (result.isEmpty() || scannedAt.isEmpty() || provider.isEmpty()) {
      return Optional.empty();
    }
    NetworkLocation.Builder location =
        NetworkLocation.builder()
            .result(result.get())
            .scannedAt(scannedAt.get())
            .provider(provider.get())
            .wifiAccessPoints(count(item, LocationHistoryTable.WIFI_ACCESS_POINTS))
            .bluetoothBeacons(count(item, LocationHistoryTable.BLUETOOTH_BEACONS));
    if (result.get().equals(NetworkLocationResult.FOUND)) {
      Optional<Double> latitude = number(item, LocationHistoryTable.LATITUDE);
      Optional<Double> longitude = number(item, LocationHistoryTable.LONGITUDE);
      Optional<Double> accuracy = number(item, LocationHistoryTable.HORIZONTAL_ERROR_M);
      if (latitude.isEmpty() || longitude.isEmpty() || accuracy.isEmpty()) {
        return Optional.empty();
      }
      location.latitude(latitude.get()).longitude(longitude.get()).accuracyM(accuracy.get());
    }
    return Optional.of(location.build());
  }

  private static int count(Map<String, AttributeValue> item, String name) {
    return number(item, name)
        .filter(n -> n >= 0 && n <= Integer.MAX_VALUE && n == Math.rint(n))
        .map(Double::intValue)
        .orElse(0);
  }

  private static Optional<String> string(Map<String, AttributeValue> item, String name) {
    AttributeValue value = item.get(name);
    return value == null ? Optional.empty() : Optional.ofNullable(value.s());
  }

  private static Optional<Double> number(Map<String, AttributeValue> item, String name) {
    AttributeValue value = item.get(name);
    if (value == null || value.n() == null) {
      return Optional.empty();
    }
    try {
      double number = Double.parseDouble(value.n());
      return Double.isFinite(number) ? Optional.of(number) : Optional.empty();
    } catch (NumberFormatException e) {
      return Optional.empty();
    }
  }

  private static Optional<Instant> instant(String text) {
    try {
      return Optional.of(Instant.parse(text));
    } catch (DateTimeParseException e) {
      return Optional.empty();
    }
  }

  private String device(String deviceId) {
    return devices
        .get(deviceId)
        .orElseThrow(() -> DeviceNotFound.builder().message("No device " + deviceId + ".").build())
        .getDeviceId();
  }

  private static String encode(String sortKey) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(sortKey.substring(TIME_PREFIX.length()).getBytes(StandardCharsets.UTF_8));
  }

  /** The sort key a {@code nextToken} names. */
  private static String tokenKey(String token) {
    String time;
    try {
      time = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      throw invalid("nextToken isn't one this API returned.");
    }
    if (!SORT_TIME.matcher(time).matches()) {
      throw invalid("nextToken isn't one this API returned.");
    }
    return TIME_PREFIX + time;
  }

  private static ValidationException invalid(String message) {
    return ValidationException.builder().message(message).build();
  }
}
