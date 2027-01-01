package tv.kenley.helios.cloud.location;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import tv.kenley.helios.cloud.common.DeviceLookup;
import tv.kenley.helios.cloud.common.Json;
import tv.kenley.helios.cloud.common.LocationHistoryTable;

/**
 * Handles one queued fix (LLD 17, section 2): parses it, finds its device and stores it. A fix that
 * can never be stored (not a 2D or 3D fix, invalid, or from a thing that isn't a registered device)
 * is logged and dropped; only a failure that a retry can fix throws.
 *
 * <p>Each fix is one put, keyed by device and fix time: the same fix again (a reconnect resends the
 * snapshot, or SQS delivers twice) replaces itself. Log lines name the device and the fix's time,
 * never its position.
 */
final class LocationRecorder {
  /** What became of a message. */
  enum Result {
    STORED,
    DROPPED
  }

  private final DeviceLookup devices;
  private final DynamoDbClient db;
  private final String table;
  private final Consumer<String> log;

  LocationRecorder(DeviceLookup devices, DynamoDbClient db, String table, Consumer<String> log) {
    this.devices = devices;
    this.db = db;
    this.table = table;
    this.log = log;
  }

  /** Handles {@code body}, one SQS message from the rule. */
  Result handle(String messageId, String body) {
    LocationReport report;
    try {
      report = LocationReport.parse(body);
    } catch (LocationReport.InvalidReportException e) {
      log.accept(line("dropped", messageId, null, null, e.getMessage()));
      return Result.DROPPED;
    }
    Optional<String> deviceId = devices.deviceId(report.thing());
    if (deviceId.isEmpty()) {
      log.accept(line("dropped", messageId, report, null, "not a registered device"));
      return Result.DROPPED;
    }
    db.putItem(
        PutItemRequest.builder().tableName(table).item(item(deviceId.get(), report)).build());
    log.accept(line("stored", messageId, report, deviceId.get(), null));
    return Result.STORED;
  }

  static Map<String, AttributeValue> item(String deviceId, LocationReport report) {
    Map<String, AttributeValue> item = new HashMap<>();
    item.put(
        LocationHistoryTable.PK, AttributeValue.fromS(LocationHistoryTable.deviceKey(deviceId)));
    item.put(
        LocationHistoryTable.SK, AttributeValue.fromS(LocationHistoryTable.sortKey(report.time())));
    item.put(LocationHistoryTable.DEVICE, AttributeValue.fromS(deviceId));
    item.put(LocationHistoryTable.SOURCE, AttributeValue.fromS(LocationHistoryTable.SOURCE_GPS));
    if (report.quality() != null) {
      item.put(LocationHistoryTable.QUALITY, AttributeValue.fromS(report.quality()));
    }
    item.put(LocationHistoryTable.MODE, AttributeValue.fromS(report.mode()));
    item.put(LocationHistoryTable.TIME, AttributeValue.fromS(report.time().toString()));
    item.put(LocationHistoryTable.LATITUDE, number(report.latitude()));
    item.put(LocationHistoryTable.LONGITUDE, number(report.longitude()));
    report.figures().forEach((attribute, value) -> item.put(attribute, number(value)));
    if (report.satellitesUsed() != null) {
      item.put(
          LocationHistoryTable.SATELLITES_USED,
          AttributeValue.fromN(Integer.toString(report.satellitesUsed())));
    }
    item.put(
        LocationHistoryTable.RECEIVED_AT, AttributeValue.fromS(report.receivedAt().toString()));
    item.put(
        LocationHistoryTable.EXPIRES_AT,
        AttributeValue.fromN(
            Long.toString(
                report.receivedAt().plus(LocationHistoryTable.RETENTION).getEpochSecond())));
    return item;
  }

  /** Plain digits: {@code Double.toString} would give {@code 1.0E-5} for small figures. */
  private static AttributeValue number(double value) {
    return AttributeValue.fromN(BigDecimal.valueOf(value).stripTrailingZeros().toPlainString());
  }

  private static String line(
      String result, String messageId, LocationReport report, String deviceId, String reason) {
    List<String> fields = new ArrayList<>();
    fields.add(Json.field("type", "location-history"));
    fields.add(Json.field("result", result));
    fields.add(Json.field("messageId", messageId));
    if (report != null) {
      fields.add(Json.field("thing", report.thing()));
      fields.add(Json.field("time", report.time().toString()));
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
