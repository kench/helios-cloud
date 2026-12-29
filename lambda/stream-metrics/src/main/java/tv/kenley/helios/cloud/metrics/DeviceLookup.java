package tv.kenley.helios.cloud.metrics;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;

/**
 * Finds the registered device behind a thing name, in the bootstrap service's devices table (its
 * {@code thingName} index, keys only). A device found is remembered for {@link #REMEMBER}, since
 * each sends a window every 10 s; a thing that isn't a device is looked up again each time.
 */
final class DeviceLookup {
  /** The devices table's index by thing name (KEYS_ONLY). */
  static final String THING_NAME_INDEX = "thingName";

  /** How long a device found is remembered. */
  static final Duration REMEMBER = Duration.ofMinutes(10);

  private record Found(String deviceId, Instant at) {}

  private final DynamoDbClient db;
  private final String table;
  private final Clock clock;
  private final Map<String, Found> found = new HashMap<>();

  DeviceLookup(DynamoDbClient db, String table, Clock clock) {
    this.db = db;
    this.table = table;
    this.clock = clock;
  }

  /** The ID of the device whose thing name is {@code thingName}, if one is registered. */
  Optional<String> deviceId(String thingName) {
    Instant now = clock.instant();
    Found known = found.get(thingName);
    if (known != null && known.at().plus(REMEMBER).isAfter(now)) {
      return Optional.of(known.deviceId());
    }
    List<Map<String, AttributeValue>> items =
        db.query(
                QueryRequest.builder()
                    .tableName(table)
                    .indexName(THING_NAME_INDEX)
                    .keyConditionExpression("thingName = :thing")
                    .expressionAttributeValues(Map.of(":thing", AttributeValue.fromS(thingName)))
                    .build())
            .items();
    // Thing names are unique (the admin API checks), so this is at most one device.
    Optional<String> deviceId =
        items.stream()
            .map(item -> item.get("deviceId"))
            .filter(value -> value != null && value.s() != null)
            .map(AttributeValue::s)
            .findFirst();
    deviceId.ifPresentOrElse(
        id -> found.put(thingName, new Found(id, now)), () -> found.remove(thingName));
    return deviceId;
  }
}
