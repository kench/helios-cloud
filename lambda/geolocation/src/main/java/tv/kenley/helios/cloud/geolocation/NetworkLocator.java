package tv.kenley.helios.cloud.geolocation;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import tv.kenley.helios.cloud.common.DeviceLookup;
import tv.kenley.helios.cloud.common.Json;
import tv.kenley.helios.cloud.common.LocationHistoryTable;
import tv.kenley.helios.cloud.events.model.BluetoothBeacon;
import tv.kenley.helios.cloud.events.model.NetworkScanInput;
import tv.kenley.helios.cloud.events.model.WifiAccessPoint;

/**
 * Handles one queued scan (LLD 18, section 5.2): parses it, finds its device, looks it up with the
 * provider, and stores the answer in {@code helios-location-history}: a found position as a row
 * with source {@code network} (mode {@code 2d}, the accuracy as the horizontal error), and the
 * lookup, found or not, as the device's {@link LocationHistoryTable#NETWORK_LATEST} item, which
 * GetDeviceLocation reads.
 *
 * <p>The provider is asked at most once a minute per device. The same set of addresses within
 * {@link #REUSE} of the last lookup reuses its answer instead of asking again (a device that
 * doesn't move sends the same scan every 15 minutes). A scan with nothing in it isn't sent.
 *
 * <p>A message that can never be stored (invalid, from a thing that isn't a registered device, or
 * too soon after the last lookup) is logged and dropped; only a failure a retry can fix (the
 * provider or DynamoDB) throws. Log lines name the device, the counts and the outcome, never an
 * address or a position.
 */
final class NetworkLocator {
  /** How long a lookup's answer is reused for the same set of addresses. */
  static final Duration REUSE = Duration.ofMinutes(15);

  /** The shortest time between two lookups for one device. */
  static final Duration MIN_INTERVAL = Duration.ofMinutes(1);

  /** What became of a message. */
  enum Result {
    FOUND,
    NOT_FOUND,
    DROPPED
  }

  private final DeviceLookup devices;
  private final DynamoDbClient db;
  private final String table;
  private final Geolocator provider;
  private final Clock clock;
  private final Consumer<String> log;

  NetworkLocator(
      DeviceLookup devices,
      DynamoDbClient db,
      String table,
      Geolocator provider,
      Clock clock,
      Consumer<String> log) {
    this.devices = devices;
    this.db = db;
    this.table = table;
    this.provider = provider;
    this.clock = clock;
    this.log = log;
  }

  /** Handles {@code body}, one SQS message from the rule. */
  Result handle(String messageId, String body) {
    ScanEvent event;
    try {
      event = ScanEvent.parse(body);
    } catch (ScanEvent.InvalidScanException e) {
      log.accept(line(messageId, null, null, "dropped", e.getMessage(), null));
      return Result.DROPPED;
    }
    Optional<String> deviceId = devices.deviceId(event.thing());
    if (deviceId.isEmpty()) {
      log.accept(line(messageId, event, null, "dropped", "not a registered device", null));
      return Result.DROPPED;
    }
    String device = deviceId.get();
    NetworkScanInput scan = event.scan();
    String digest = digest(scan);
    Instant now = clock.instant();
    Map<String, AttributeValue> latest = latest(device);

    Geolocator.Answer answer;
    String how;
    Instant lookedUp = lookedUp(latest);
    if (lookedUp != null
        && digest.equals(string(latest, LocationHistoryTable.SCAN_DIGEST))
        && now.isBefore(lookedUp.plus(REUSE))) {
      answer = previous(latest);
      how = "reused";
    } else if (lookedUp != null && now.isBefore(lookedUp.plus(MIN_INTERVAL))) {
      log.accept(line(messageId, event, device, "dropped", "under a minute since the last", null));
      return Result.DROPPED;
    } else if (scan.getWifi().isEmpty() && scan.getBluetooth().isEmpty()) {
      answer = new Geolocator.NotFound("nothing to look up");
      how = "empty";
      lookedUp = now;
    } else {
      answer = provider.locate(scan);
      how = "asked";
      lookedUp = now;
    }

    Instant scannedAt = sortable(scan.getScannedAt(), event.receivedAt());
    if (answer instanceof Geolocator.Found found) {
      db.putItem(
          PutItemRequest.builder()
              .tableName(table)
              .item(row(device, scannedAt, event.receivedAt(), found))
              .build());
    }
    db.putItem(
        PutItemRequest.builder()
            .tableName(table)
            .item(latestItem(device, scan, scannedAt, event.receivedAt(), answer, digest, lookedUp))
            .build());
    boolean isFound = answer instanceof Geolocator.Found;
    log.accept(
        line(
            messageId,
            event,
            device,
            isFound ? "found" : "not_found",
            answer instanceof Geolocator.NotFound notFound ? notFound.reason() : null,
            how));
    return isFound ? Result.FOUND : Result.NOT_FOUND;
  }

  private Map<String, AttributeValue> latest(String device) {
    Map<String, AttributeValue> item =
        db.getItem(
                GetItemRequest.builder()
                    .tableName(table)
                    .key(
                        Map.of(
                            LocationHistoryTable.PK,
                            AttributeValue.fromS(LocationHistoryTable.deviceKey(device)),
                            LocationHistoryTable.SK,
                            AttributeValue.fromS(LocationHistoryTable.NETWORK_LATEST)))
                    .consistentRead(true)
                    .build())
            .item();
    return item == null ? Map.of() : item;
  }

  private static Instant lookedUp(Map<String, AttributeValue> latest) {
    String text = string(latest, LocationHistoryTable.LOOKED_UP_AT);
    if (text == null) {
      return null;
    }
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  /** The answer the last lookup stored. */
  private static Geolocator.Answer previous(Map<String, AttributeValue> latest) {
    if ("found".equals(string(latest, LocationHistoryTable.RESULT))) {
      Double latitude = number(latest, LocationHistoryTable.LATITUDE);
      Double longitude = number(latest, LocationHistoryTable.LONGITUDE);
      Double accuracy = number(latest, LocationHistoryTable.HORIZONTAL_ERROR_M);
      if (latitude != null && longitude != null && accuracy != null) {
        return new Geolocator.Found(latitude, longitude, accuracy);
      }
    }
    return new Geolocator.NotFound("the same scan wasn't found before");
  }

  /** A history row for a found position. */
  private Map<String, AttributeValue> row(
      String device, Instant scannedAt, Instant receivedAt, Geolocator.Found found) {
    Map<String, AttributeValue> item = keyed(device, LocationHistoryTable.sortKey(scannedAt));
    item.put(
        LocationHistoryTable.SOURCE, AttributeValue.fromS(LocationHistoryTable.SOURCE_NETWORK));
    item.put(LocationHistoryTable.MODE, AttributeValue.fromS("2d"));
    item.put(LocationHistoryTable.TIME, AttributeValue.fromS(scannedAt.toString()));
    position(item, found);
    item.put(LocationHistoryTable.PROVIDER, AttributeValue.fromS(provider.name()));
    // The contract's receivedAt for a network position is the scan; the TTL counts from when AWS
    // IoT received it, so a wrong device clock can't keep a row.
    item.put(LocationHistoryTable.RECEIVED_AT, AttributeValue.fromS(scannedAt.toString()));
    item.put(LocationHistoryTable.EXPIRES_AT, expiry(receivedAt));
    return item;
  }

  private Map<String, AttributeValue> latestItem(
      String device,
      NetworkScanInput scan,
      Instant scannedAt,
      Instant receivedAt,
      Geolocator.Answer answer,
      String digest,
      Instant lookedUp) {
    Map<String, AttributeValue> item = keyed(device, LocationHistoryTable.NETWORK_LATEST);
    boolean found = answer instanceof Geolocator.Found;
    item.put(LocationHistoryTable.RESULT, AttributeValue.fromS(found ? "found" : "not_found"));
    if (answer instanceof Geolocator.Found position) {
      position(item, position);
    }
    item.put(LocationHistoryTable.SCANNED_AT, AttributeValue.fromS(scannedAt.toString()));
    item.put(
        LocationHistoryTable.WIFI_ACCESS_POINTS,
        AttributeValue.fromN(Integer.toString(scan.getWifi().size())));
    item.put(
        LocationHistoryTable.BLUETOOTH_BEACONS,
        AttributeValue.fromN(Integer.toString(scan.getBluetooth().size())));
    item.put(LocationHistoryTable.PROVIDER, AttributeValue.fromS(provider.name()));
    item.put(LocationHistoryTable.SCAN_DIGEST, AttributeValue.fromS(digest));
    item.put(LocationHistoryTable.LOOKED_UP_AT, AttributeValue.fromS(lookedUp.toString()));
    item.put(LocationHistoryTable.EXPIRES_AT, expiry(receivedAt));
    return item;
  }

  private static Map<String, AttributeValue> keyed(String device, String sortKey) {
    Map<String, AttributeValue> item = new HashMap<>();
    item.put(LocationHistoryTable.PK, AttributeValue.fromS(LocationHistoryTable.deviceKey(device)));
    item.put(LocationHistoryTable.SK, AttributeValue.fromS(sortKey));
    item.put(LocationHistoryTable.DEVICE, AttributeValue.fromS(device));
    return item;
  }

  private static void position(Map<String, AttributeValue> item, Geolocator.Found found) {
    item.put(LocationHistoryTable.LATITUDE, numeric(found.latitude()));
    item.put(LocationHistoryTable.LONGITUDE, numeric(found.longitude()));
    item.put(LocationHistoryTable.HORIZONTAL_ERROR_M, numeric(found.accuracyM()));
  }

  private static AttributeValue expiry(Instant receivedAt) {
    return AttributeValue.fromN(
        Long.toString(receivedAt.plus(LocationHistoryTable.RETENTION).getEpochSecond()));
  }

  /** The scan's time, or when it was received if the table can't sort it. */
  private static Instant sortable(Instant scannedAt, Instant receivedAt) {
    try {
      LocationHistoryTable.sortKey(scannedAt);
      return scannedAt;
    } catch (IllegalArgumentException e) {
      return receivedAt;
    }
  }

  /**
   * A digest of the scan's addresses, in order, so the same set can reuse an answer. Stored, never
   * logged: it's derived from addresses that locate the device.
   */
  static String digest(NetworkScanInput scan) {
    List<String> addresses = new ArrayList<>();
    Stream.concat(
            scan.getWifi().stream().map(WifiAccessPoint::getBssid).map(a -> "w:" + a),
            scan.getBluetooth().stream().map(BluetoothBeacon::getAddress).map(a -> "b:" + a))
        .sorted()
        .forEach(addresses::add);
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(String.join(",", addresses).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("no SHA-256", e);
    }
  }

  /** Plain digits: {@code Double.toString} would give {@code 1.0E-5} for small figures. */
  private static AttributeValue numeric(double value) {
    return AttributeValue.fromN(BigDecimal.valueOf(value).stripTrailingZeros().toPlainString());
  }

  private static String string(Map<String, AttributeValue> item, String name) {
    AttributeValue value = item.get(name);
    return value == null ? null : value.s();
  }

  private static Double number(Map<String, AttributeValue> item, String name) {
    AttributeValue value = item.get(name);
    if (value == null || value.n() == null) {
      return null;
    }
    try {
      return Double.valueOf(value.n());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static String line(
      String messageId,
      ScanEvent event,
      String deviceId,
      String result,
      String reason,
      String how) {
    List<String> fields = new ArrayList<>();
    fields.add(Json.field("type", "geolocation"));
    fields.add(Json.field("result", result));
    fields.add(Json.field("messageId", messageId));
    if (event != null) {
      fields.add(Json.field("thing", event.thing()));
      fields.add("\"wifi\":" + event.scan().getWifi().size());
      fields.add("\"bluetooth\":" + event.scan().getBluetooth().size());
    }
    if (deviceId != null) {
      fields.add(Json.field("deviceId", deviceId));
    }
    if (how != null) {
      fields.add(Json.field("lookup", how));
    }
    if (reason != null) {
      fields.add(Json.field("reason", reason));
    }
    return "{" + String.join(",", fields) + "}";
  }
}
