package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse;

class DevicePresenceTest {
  static final String ID = DeviceDirectoryTest.ID;
  static final String THING = DeviceDirectoryTest.THING;
  static final Instant AT = Instant.parse("2026-12-11T18:00:00.123Z");

  static DynamoDbClient db(List<Map<String, AttributeValue>> found) {
    DynamoDbClient db = mock(DynamoDbClient.class);
    when(db.query(any(QueryRequest.class)))
        .thenReturn(QueryResponse.builder().items(found).build());
    when(db.updateItem(any(UpdateItemRequest.class)))
        .thenReturn(UpdateItemResponse.builder().build());
    return db;
  }

  @Test
  void recordsTheDeviceWithThatThingName() {
    DynamoDbClient db = db(List.of(Map.of("deviceId", AttributeValue.fromS(ID))));

    assertTrue(new DevicePresence(db, "devices").record(THING, true, AT));

    ArgumentCaptor<QueryRequest> query = ArgumentCaptor.forClass(QueryRequest.class);
    verify(db).query(query.capture());
    assertEquals("devices", query.getValue().tableName());
    assertEquals("thingName", query.getValue().indexName());
    assertEquals(
        AttributeValue.fromS(THING), query.getValue().expressionAttributeValues().get(":thing"));
    ArgumentCaptor<UpdateItemRequest> update = ArgumentCaptor.forClass(UpdateItemRequest.class);
    verify(db).updateItem(update.capture());
    UpdateItemRequest request = update.getValue();
    assertEquals(Map.of("deviceId", AttributeValue.fromS(ID)), request.key());
    // Only presence, only on a device that exists, and only over an older event.
    assertEquals("SET presence = :presence", request.updateExpression());
    assertEquals(
        "attribute_exists(deviceId)"
            + " AND (attribute_not_exists(presence) OR presence.changedAt < :at)",
        request.conditionExpression());
    AttributeValue at = AttributeValue.fromN(Long.toString(AT.toEpochMilli()));
    assertEquals(at, request.expressionAttributeValues().get(":at"));
    assertEquals(
        AttributeValue.fromM(Map.of("connected", AttributeValue.fromBool(true), "changedAt", at)),
        request.expressionAttributeValues().get(":presence"));
  }

  @Test
  void recordsDisconnect() {
    DynamoDbClient db = db(List.of(Map.of("deviceId", AttributeValue.fromS(ID))));

    assertTrue(new DevicePresence(db, "devices").record(THING, false, AT));

    ArgumentCaptor<UpdateItemRequest> update = ArgumentCaptor.forClass(UpdateItemRequest.class);
    verify(db).updateItem(update.capture());
    assertEquals(
        AttributeValue.fromBool(false),
        update.getValue().expressionAttributeValues().get(":presence").m().get("connected"));
  }

  @Test
  void olderEventChangesNothing() {
    DynamoDbClient db = db(List.of(Map.of("deviceId", AttributeValue.fromS(ID))));
    when(db.updateItem(any(UpdateItemRequest.class)))
        .thenThrow(ConditionalCheckFailedException.builder().message("older").build());

    assertFalse(new DevicePresence(db, "devices").record(THING, false, AT));
  }

  @Test
  void otherClientsChangeNothing() {
    DynamoDbClient db = db(List.of());

    assertFalse(new DevicePresence(db, "devices").record("someone-else", true, AT));

    verify(db, never()).updateItem(any(UpdateItemRequest.class));
  }

  @Test
  void skipsIndexEntryWithoutDeviceId() {
    Map<String, AttributeValue> odd = new HashMap<>();
    odd.put("thingName", AttributeValue.fromS(THING));
    DynamoDbClient db = db(List.of(odd));

    assertFalse(new DevicePresence(db, "devices").record(THING, true, AT));

    verify(db, never()).updateItem(any(UpdateItemRequest.class));
  }
}
