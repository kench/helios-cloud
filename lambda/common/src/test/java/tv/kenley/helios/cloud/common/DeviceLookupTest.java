package tv.kenley.helios.cloud.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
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
  static final String THING = "t-01JD5VY2K7M9Q4R6T8V0X2Z4B6";
  static final String DEVICE = "d-01JD5VY2K7M9Q4R6T8V0X2Z4B6";
  static final Duration REMEMBER = Duration.ofMinutes(10);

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
  final DeviceLookup lookup = new DeviceLookup(db, "Devices", clock, REMEMBER);

  static QueryResponse found(String... ids) {
    return QueryResponse.builder()
        .items(
            List.of(ids).stream().map(id -> Map.of("deviceId", AttributeValue.fromS(id))).toList())
        .build();
  }

  @Test
  void findsDevicesByThingNameAndRemembersThem() {
    when(db.query(any(QueryRequest.class))).thenReturn(found(DEVICE));

    assertEquals(Optional.of(DEVICE), lookup.deviceId(THING));
    now = now.plusSeconds(60);
    assertEquals(Optional.of(DEVICE), lookup.deviceId(THING));

    verify(db, times(1))
        .query(
            QueryRequest.builder()
                .tableName("Devices")
                .indexName("thingName")
                .keyConditionExpression("thingName = :thing")
                .expressionAttributeValues(Map.of(":thing", AttributeValue.fromS(THING)))
                .build());
  }

  @Test
  void looksAgainLater() {
    when(db.query(any(QueryRequest.class))).thenReturn(found(DEVICE), found());

    lookup.deviceId(THING);
    now = now.plus(REMEMBER);

    assertEquals(Optional.empty(), lookup.deviceId(THING));
    assertEquals(Optional.empty(), lookup.deviceId(THING));
    verify(db, times(3)).query(any(QueryRequest.class));
  }

  @Test
  void withoutMemoryLooksEachTime() {
    DeviceLookup each = new DeviceLookup(db, "Devices", clock, Duration.ZERO);
    when(db.query(any(QueryRequest.class))).thenReturn(found(DEVICE), found());

    assertEquals(Optional.of(DEVICE), each.deviceId(THING));
    assertEquals(Optional.empty(), each.deviceId(THING));
    verify(db, times(2)).query(any(QueryRequest.class));
  }

  @Test
  void refusesNegativeMemory() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new DeviceLookup(db, "Devices", clock, Duration.ofSeconds(-1)));
  }

  @Test
  void ignoresItemsWithoutDeviceIds() {
    when(db.query(any(QueryRequest.class)))
        .thenReturn(QueryResponse.builder().items(List.of(Map.of())).build());

    assertEquals(Optional.empty(), lookup.deviceId(THING));
  }
}
