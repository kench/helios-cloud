package tv.kenley.helios.cloud.control;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

/**
 * Whether each device is connected to AWS IoT now, kept in its row of the devices table as {@code
 * presence}: a map of {@code connected} (a boolean) and {@code changedAt} (epoch milliseconds of
 * the connect or disconnect). {@link DeviceDirectory} returns it as a device's {@code connected}
 * and {@code connectionChangedAt}.
 *
 * <p>AWS IoT may deliver lifecycle events late or out of order, so an event only replaces an older
 * one. It only ever writes {@code presence}, and only to a device that exists.
 */
final class DevicePresence {
  /** The devices table's index by thing name (KEYS_ONLY): a device's MQTT client ID. */
  static final String THING_NAME_INDEX = "thingName";

  private final DynamoDbClient db;
  private final String table;

  DevicePresence(DynamoDbClient db, String table) {
    this.db = db;
    this.table = table;
  }

  /**
   * Records that the device whose thing name is {@code thingName} connected or disconnected at
   * {@code at}, unless a later event is already recorded.
   *
   * @return whether a device's presence changed: false for a client that isn't a device, or an
   *     event older than the one recorded
   */
  boolean record(String thingName, boolean connected, Instant at) {
    List<Map<String, AttributeValue>> devices =
        db.query(
                QueryRequest.builder()
                    .tableName(table)
                    .indexName(THING_NAME_INDEX)
                    .keyConditionExpression("thingName = :thing")
                    .expressionAttributeValues(Map.of(":thing", AttributeValue.fromS(thingName)))
                    .build())
            .items();
    boolean changed = false;
    // Thing names are unique (the admin API checks), so this is at most one device.
    for (Map<String, AttributeValue> device : devices) {
      AttributeValue deviceId = device.get("deviceId");
      if (deviceId != null && update(deviceId, connected, at)) {
        changed = true;
      }
    }
    return changed;
  }

  private boolean update(AttributeValue deviceId, boolean connected, Instant at) {
    AttributeValue changedAt = AttributeValue.fromN(Long.toString(at.toEpochMilli()));
    try {
      db.updateItem(
          UpdateItemRequest.builder()
              .tableName(table)
              .key(Map.of("deviceId", deviceId))
              .updateExpression("SET presence = :presence")
              .conditionExpression(
                  "attribute_exists(deviceId)"
                      + " AND (attribute_not_exists(presence) OR presence.changedAt < :at)")
              .expressionAttributeValues(
                  Map.of(
                      ":presence",
                      AttributeValue.fromM(
                          Map.of(
                              "connected",
                              AttributeValue.fromBool(connected),
                              "changedAt",
                              changedAt)),
                      ":at",
                      changedAt))
              .build());
      return true;
    } catch (ConditionalCheckFailedException e) {
      return false;
    }
  }
}
