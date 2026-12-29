package tv.kenley.helios.cloud.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

class DeviceLookupTest {
  static final String DEVICE = AggregatorTest.DEVICE;

  final DynamoDbClient db = mock(DynamoDbClient.class);
  Instant now = Instant.parse("2026-12-28T20:00:00Z");
  final Clock clock =
      new Clock() {
        @Override
        public ZoneId getZone() {
          return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
          return this;
        }

        @Override
        public Instant instant() {
          return now;
        }
      };
  final DeviceLookup lookup = new DeviceLookup(db, "Devices", clock);

  static QueryResponse found(String... ids) {
    return QueryResponse.builder()
        .items(
            List.of(ids).stream().map(id -> Map.of("deviceId", AttributeValue.fromS(id))).toList())
        .build();
  }

  @Test
  void findsDevicesByThingNameAndRemembersThem() {
    when(db.query(any(QueryRequest.class))).thenReturn(found(DEVICE));

    assertEquals(Optional.of(DEVICE), lookup.deviceId(Vectors.THING));
    now = now.plusSeconds(60);
    assertEquals(Optional.of(DEVICE), lookup.deviceId(Vectors.THING));

    verify(db, times(1))
        .query(
            QueryRequest.builder()
                .tableName("Devices")
                .indexName("thingName")
                .keyConditionExpression("thingName = :thing")
                .expressionAttributeValues(Map.of(":thing", AttributeValue.fromS(Vectors.THING)))
                .build());
  }

  @Test
  void looksAgainLater() {
    when(db.query(any(QueryRequest.class))).thenReturn(found(DEVICE), found());

    lookup.deviceId(Vectors.THING);
    now = now.plus(DeviceLookup.REMEMBER);

    assertEquals(Optional.empty(), lookup.deviceId(Vectors.THING));
    assertEquals(Optional.empty(), lookup.deviceId(Vectors.THING));
    verify(db, times(3)).query(any(QueryRequest.class));
  }
}
