package tv.kenley.helios.cloud.control;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.smithy.java.framework.model.ValidationException;
import tv.kenley.helios.cloud.control.model.DeviceRole;
import tv.kenley.helios.cloud.control.model.DeviceStatus;
import tv.kenley.helios.cloud.control.model.DeviceSummary;

/**
 * The bootstrap service's devices table: the Control API lists and looks up devices there, with the
 * teams that may use them ({@code access}, set by the admin API), and changes only their names (a
 * label for people). It never sees or changes PINs (the projection leaves them out, and the updates
 * touch only {@code name} and {@code updatedAt}).
 */
final class DeviceDirectory {
  /** The attributes read: never the PIN. {@code status} and {@code name} are reserved words. */
  private static final String PROJECTION =
      "deviceId, thingName, #name, #role, #status, lastSeen, presence, #access";

  private static final Map<String, String> NAMES =
      Map.of("#name", "name", "#role", "role", "#status", "status", "#access", "access");

  /** Only what an access decision needs. */
  private static final String ACCESS_PROJECTION = "deviceId, #access";

  private final DynamoDbClient db;
  private final String table;
  private final Clock clock;

  DeviceDirectory(DynamoDbClient db, String table, Clock clock) {
    this.db = db;
    this.table = table;
    this.clock = clock;
  }

  /**
   * A page of devices, each with its {@code access} (team ID to level, empty for none), and the
   * token for the next one, if there is one.
   */
  record Page(
      List<DeviceSummary> devices, Map<String, Map<String, String>> access, String nextToken) {
    Page {
      access = Map.copyOf(access);
    }
  }

  /** The device {@code deviceId}, if there's one. */
  Optional<DeviceSummary> get(String deviceId) {
    Map<String, AttributeValue> item =
        db.getItem(
                GetItemRequest.builder()
                    .tableName(table)
                    .key(Map.of("deviceId", AttributeValue.fromS(deviceId)))
                    .projectionExpression(PROJECTION)
                    .expressionAttributeNames(NAMES)
                    .build())
            .item();
    return item == null || item.isEmpty() ? Optional.empty() : summary(item);
  }

  /**
   * The {@code access} of the device {@code deviceId} (team ID to level, empty for none), if
   * there's such a device.
   */
  Optional<Map<String, String>> access(String deviceId) {
    Map<String, AttributeValue> item =
        db.getItem(
                GetItemRequest.builder()
                    .tableName(table)
                    .key(Map.of("deviceId", AttributeValue.fromS(deviceId)))
                    .projectionExpression(ACCESS_PROJECTION)
                    .expressionAttributeNames(Map.of("#access", "access"))
                    .build())
            .item();
    return item == null || item.isEmpty() ? Optional.empty() : Optional.of(accessOf(item));
  }

  /**
   * Names the device {@code deviceId} {@code name} (already validated as a DeviceName), or removes
   * its name when {@code name} is {@code null}. Only if the device exists.
   *
   * @return the device as it is now, or empty if there's no such device
   */
  Optional<DeviceSummary> rename(String deviceId, String name) {
    Map<String, AttributeValue> values = new java.util.HashMap<>();
    values.put(":now", AttributeValue.fromS(clock.instant().toString()));
    String expression;
    if (name == null) {
      expression = "SET updatedAt = :now REMOVE #name";
    } else {
      expression = "SET #name = :name, updatedAt = :now";
      values.put(":name", AttributeValue.fromS(name));
    }
    try {
      db.updateItem(
          UpdateItemRequest.builder()
              .tableName(table)
              .key(Map.of("deviceId", AttributeValue.fromS(deviceId)))
              .updateExpression(expression)
              .conditionExpression("attribute_exists(deviceId)")
              .expressionAttributeNames(Map.of("#name", "name"))
              .expressionAttributeValues(values)
              .build());
    } catch (ConditionalCheckFailedException e) {
      return Optional.empty();
    }
    return get(deviceId);
  }

  /**
   * Up to {@code limit} devices after {@code nextToken} (from a previous page, or {@code null}).
   *
   * @throws ValidationException if {@code nextToken} isn't one this API returned
   */
  Page list(String nextToken, int limit) {
    ScanRequest.Builder scan =
        ScanRequest.builder()
            .tableName(table)
            .limit(limit)
            .projectionExpression(PROJECTION)
            .expressionAttributeNames(NAMES);
    if (nextToken != null) {
      scan.exclusiveStartKey(Map.of("deviceId", AttributeValue.fromS(decodeToken(nextToken))));
    }
    ScanResponse response = db.scan(scan.build());
    List<DeviceSummary> devices = new java.util.ArrayList<>();
    Map<String, Map<String, String>> access = new java.util.HashMap<>();
    for (Map<String, AttributeValue> item : response.items()) {
      summary(item)
          .ifPresent(device -> {
            devices.add(device);
            access.put(device.getDeviceId(), accessOf(item));
          });
    }
    String next =
        response.hasLastEvaluatedKey() && response.lastEvaluatedKey().containsKey("deviceId")
            ? encodeToken(response.lastEvaluatedKey().get("deviceId").s())
            : null;
    return new Page(devices, access, next);
  }

  private static Optional<DeviceSummary> summary(Map<String, AttributeValue> item) {
    String deviceId = string(item, "deviceId");
    String thingName = string(item, "thingName");
    String role = string(item, "role");
    String status = string(item, "status");
    if (deviceId == null
        || thingName == null
        || DeviceRole.values().stream().noneMatch(k -> k.getValue().equals(role))
        || DeviceStatus.values().stream().noneMatch(k -> k.getValue().equals(status))) {
      return Optional.empty();
    }
    DeviceSummary.Builder summary =
        DeviceSummary.builder()
            .deviceId(deviceId)
            .thingName(thingName)
            .role(DeviceRole.from(role))
            .status(DeviceStatus.from(status));
    Optional.ofNullable(string(item, "name")).ifPresent(summary::name);
    Optional.ofNullable(item.get("lastSeen"))
        .filter(AttributeValue::hasM)
        .map(seen -> seen.m().get("heliosVersion"))
        .map(AttributeValue::s)
        .ifPresent(summary::heliosVersion);
    // Written by DevicePresence from AWS IoT's lifecycle events; absent until the first one.
    Optional.ofNullable(item.get("presence"))
        .filter(AttributeValue::hasM)
        .map(AttributeValue::m)
        .ifPresent(presence -> {
          Optional.ofNullable(presence.get("connected"))
              .map(AttributeValue::bool)
              .ifPresent(summary::connected);
          Optional.ofNullable(presence.get("changedAt"))
              .map(AttributeValue::n)
              .map(Long::parseLong)
              .map(Instant::ofEpochMilli)
              .ifPresent(summary::connectionChangedAt);
        });
    return Optional.of(summary.build());
  }

  /** An item's {@code access} map, as strings: only string values count. */
  private static Map<String, String> accessOf(Map<String, AttributeValue> item) {
    AttributeValue access = item.get("access");
    if (access == null || !access.hasM()) {
      return Map.of();
    }
    Map<String, String> teams = new java.util.HashMap<>();
    access
        .m()
        .forEach((team, level) -> {
          if (level.s() != null) {
            teams.put(team, level.s());
          }
        });
    return Map.copyOf(teams);
  }

  private static String string(Map<String, AttributeValue> item, String name) {
    AttributeValue value = item.get(name);
    return value == null ? null : value.s();
  }

  static String encodeToken(String deviceId) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(deviceId.getBytes(StandardCharsets.UTF_8));
  }

  static String decodeToken(String token) {
    try {
      String deviceId = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
      if (!deviceId.matches("^d-[0-9A-HJKMNP-TV-Z]{26}$")) {
        throw new IllegalArgumentException(deviceId);
      }
      return deviceId;
    } catch (IllegalArgumentException e) {
      throw ValidationException.builder().message("nextToken isn't from this API.").build();
    }
  }
}
