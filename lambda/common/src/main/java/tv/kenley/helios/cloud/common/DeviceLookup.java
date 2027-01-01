package tv.kenley.helios.cloud.common;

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
 * {@code thingName} index, keys only), for the Lambdas that take devices' messages from IoT rules
 * (stream-metrics, location-history). A device found may be remembered for a while, set per Lambda;
 * a thing that isn't a device is looked up again each time.
 */
public final class DeviceLookup {
  /** The devices table's index by thing name (KEYS_ONLY). */
  public static final String THING_NAME_INDEX = "thingName";

  private record Found(String deviceId, Instant at) {}

  private final DynamoDbClient db;
  private final String table;
  private final Clock clock;
  private final Duration remember;
  private final Map<String, Found> found = new HashMap<>();

  /**
   * A lookup in {@code table}.
   *
   * @param remember how long a device found is remembered; {@link Duration#ZERO} looks it up each
   *     time
   */
  public DeviceLookup(DynamoDbClient db, String table, Clock clock, Duration remember) {
    if (remember.isNegative()) {
      throw new IllegalArgumentException("remember must not be negative: " + remember);
    }
    this.db = db;
    this.table = table;
    this.clock = clock;
    this.remember = remember;
  }

  /** The ID of the device whose thing name is {@code thingName}, if one is registered. */
  public Optional<String> deviceId(String thingName) {
    Instant now = clock.instant();
    Found known = found.get(thingName);
    if (known != null && known.at().plus(remember).isAfter(now)) {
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
    if (deviceId.isPresent() && remember.isPositive()) {
      found.put(thingName, new Found(deviceId.get(), now));
    } else {
      found.remove(thingName);
    }
    return deviceId;
  }
}
