package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse;
import software.amazon.smithy.java.framework.model.ValidationException;
import tv.kenley.helios.cloud.control.model.DeviceRole;
import tv.kenley.helios.cloud.control.model.DeviceSummary;

class DeviceDirectoryTest {
  static final String ID = "d-01M80KB9C9T0ZSPC64NZVY1QRA";
  static final String THING = "t-01M80KAX049HNYQ4K9NYP8SNFH";
  static final Instant NOW = Instant.parse("2026-12-03T23:00:00Z");

  static DeviceDirectory directory(DynamoDbClient db) {
    return new DeviceDirectory(db, "devices", Clock.fixed(NOW, ZoneOffset.UTC));
  }

  static Map<String, AttributeValue> named(String id, String name) {
    Map<String, AttributeValue> item = new HashMap<>(item(id, "transcoder"));
    item.put("name", AttributeValue.fromS(name));
    return item;
  }

  static Map<String, AttributeValue> item(String id, String role) {
    return Map.of(
        "deviceId", AttributeValue.fromS(id),
        "thingName", AttributeValue.fromS(THING),
        "role", AttributeValue.fromS(role),
        "status", AttributeValue.fromS("active"),
        "lastSeen", AttributeValue.fromM(Map.of("heliosVersion", AttributeValue.fromS("0.3.0"))));
  }

  @Test
  void getsDeviceWithoutItsPin() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    when(db.getItem(any(GetItemRequest.class)))
        .thenReturn(GetItemResponse.builder().item(item(ID, "transcoder")).build());
    DeviceSummary device = directory(db).get(ID).orElseThrow();
    assertEquals(THING, device.getThingName());
    assertEquals(DeviceRole.TRANSCODER, device.getRole());
    assertEquals("0.3.0", device.getHeliosVersion());
    ArgumentCaptor<GetItemRequest> request = ArgumentCaptor.forClass(GetItemRequest.class);
    verify(db).getItem(request.capture());
    assertEquals("devices", request.getValue().tableName());
    assertFalse(request.getValue().projectionExpression().contains("pin"));
  }

  @Test
  void readsEveryRole() {
    for (DeviceRole role : DeviceRole.values()) {
      DynamoDbClient db = mock(DynamoDbClient.class);
      when(db.getItem(any(GetItemRequest.class)))
          .thenReturn(GetItemResponse.builder().item(item(ID, role.getValue())).build());
      assertEquals(role, directory(db).get(ID).orElseThrow().getRole());
    }
    assertTrue(DeviceRole.values().contains(DeviceRole.ROUTER), "the GL.iNet Mudi 7");
  }

  @Test
  void readsWhetherItsConnected() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    Map<String, AttributeValue> item = new HashMap<>(item(ID, "scanner"));
    item.put(
        "presence",
        AttributeValue.fromM(
            Map.of(
                "connected", AttributeValue.fromBool(true),
                "changedAt", AttributeValue.fromN(Long.toString(NOW.toEpochMilli())))));
    when(db.getItem(any(GetItemRequest.class)))
        .thenReturn(GetItemResponse.builder().item(item).build());
    DeviceSummary device = directory(db).get(ID).orElseThrow();
    assertEquals(true, device.isConnected());
    assertEquals(NOW, device.getConnectionChangedAt());
    ArgumentCaptor<GetItemRequest> request = ArgumentCaptor.forClass(GetItemRequest.class);
    verify(db).getItem(request.capture());
    assertTrue(request.getValue().projectionExpression().contains("presence"));
  }

  @Test
  void connectionIsUnknownUntilTheFirstEvent() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    when(db.getItem(any(GetItemRequest.class)))
        .thenReturn(GetItemResponse.builder().item(item(ID, "scanner")).build());
    DeviceSummary device = directory(db).get(ID).orElseThrow();
    assertNull(device.isConnected());
    assertNull(device.getConnectionChangedAt());
    // A presence that isn't a map, or a map without its fields, says nothing either.
    Map<String, AttributeValue> odd = new HashMap<>(item(ID, "scanner"));
    odd.put("presence", AttributeValue.fromS("connected"));
    when(db.getItem(any(GetItemRequest.class)))
        .thenReturn(GetItemResponse.builder().item(odd).build());
    assertNull(directory(db).get(ID).orElseThrow().isConnected());
    odd.put("presence", AttributeValue.fromM(Map.of()));
    assertNull(directory(db).get(ID).orElseThrow().isConnected());
  }

  @Test
  void missingOrUnreadableDeviceIsNone() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    when(db.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().build());
    assertTrue(directory(db).get(ID).isEmpty());
    when(db.getItem(any(GetItemRequest.class)))
        .thenReturn(GetItemResponse.builder().item(item(ID, "spaceship")).build());
    assertTrue(directory(db).get(ID).isEmpty());
  }

  /** An item with {@code access} set to {@code access}. */
  static Map<String, AttributeValue> withAccess(String id, AttributeValue access) {
    Map<String, AttributeValue> item = new HashMap<>(item(id, "transcoder"));
    item.put("access", access);
    return item;
  }

  @Test
  void readsWhichTeamsMayUseTheDevice() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    when(db.getItem(any(GetItemRequest.class)))
        .thenReturn(
            GetItemResponse.builder()
                .item(
                    withAccess(
                        ID,
                        AttributeValue.fromM(
                            Map.of(
                                "team-a", AttributeValue.fromS("write"),
                                "team-b", AttributeValue.fromN("1")))))
                .build());
    assertEquals(Map.of("team-a", "write"), directory(db).access(ID).orElseThrow());
    ArgumentCaptor<GetItemRequest> request = ArgumentCaptor.forClass(GetItemRequest.class);
    verify(db).getItem(request.capture());
    assertEquals("deviceId, #access", request.getValue().projectionExpression());
    assertEquals(Map.of("#access", "access"), request.getValue().expressionAttributeNames());
  }

  @Test
  void devicesWithoutAccessHaveNoneAndMissingOnesAreEmpty() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    when(db.getItem(any(GetItemRequest.class)))
        .thenReturn(GetItemResponse.builder().item(item(ID, "transcoder")).build())
        .thenReturn(
            GetItemResponse.builder().item(withAccess(ID, AttributeValue.fromS("write"))).build())
        .thenReturn(GetItemResponse.builder().build());
    DeviceDirectory directory = directory(db);
    assertEquals(Map.of(), directory.access(ID).orElseThrow());
    assertEquals(Map.of(), directory.access(ID).orElseThrow(), "not a map");
    assertTrue(directory.access(ID).isEmpty());
  }

  @Test
  void listsEachDevicesAccess() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    String other = "d-01KXQ0000000000000000000ZZ";
    when(db.scan(any(ScanRequest.class)))
        .thenReturn(
            ScanResponse.builder()
                .items(
                    withAccess(ID, AttributeValue.fromM(Map.of("t", AttributeValue.fromS("read")))),
                    item(other, "scanner"))
                .build());
    DeviceDirectory.Page page = directory(db).list(null, 10);
    assertEquals(Map.of(ID, Map.of("t", "read"), other, Map.of()), page.access());
    ArgumentCaptor<ScanRequest> scan = ArgumentCaptor.forClass(ScanRequest.class);
    verify(db).scan(scan.capture());
    assertTrue(scan.getValue().projectionExpression().contains("#access"));
    assertEquals("access", scan.getValue().expressionAttributeNames().get("#access"));
  }

  @Test
  void listsPagesWithOpaqueTokens() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    when(db.scan(any(ScanRequest.class)))
        .thenReturn(
            ScanResponse.builder()
                .items(item(ID, "transcoder"), Map.of("deviceId", AttributeValue.fromS("broken")))
                .lastEvaluatedKey(Map.of("deviceId", AttributeValue.fromS(ID)))
                .build())
        .thenReturn(ScanResponse.builder().items(item(ID, "scanner")).build());
    DeviceDirectory directory = directory(db);
    DeviceDirectory.Page first = directory.list(null, 10);
    assertEquals(1, first.devices().size(), "the unreadable item is skipped");
    assertEquals(DeviceDirectory.encodeToken(ID), first.nextToken());
    DeviceDirectory.Page second = directory.list(first.nextToken(), 10);
    assertNull(second.nextToken());
    ArgumentCaptor<ScanRequest> scan = ArgumentCaptor.forClass(ScanRequest.class);
    verify(db, org.mockito.Mockito.times(2)).scan(scan.capture());
    assertEquals(10, scan.getAllValues().get(0).limit());
    assertEquals(ID, scan.getAllValues().get(1).exclusiveStartKey().get("deviceId").s());
  }

  @Test
  void readsTheName() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    when(db.getItem(any(GetItemRequest.class)))
        .thenReturn(GetItemResponse.builder().item(named(ID, "Orange Pi backpack")).build());
    assertEquals("Orange Pi backpack", directory(db).get(ID).orElseThrow().getName());
    ArgumentCaptor<GetItemRequest> request = ArgumentCaptor.forClass(GetItemRequest.class);
    verify(db).getItem(request.capture());
    assertTrue(request.getValue().projectionExpression().contains("#name"));
    assertEquals("name", request.getValue().expressionAttributeNames().get("#name"));
    when(db.getItem(any(GetItemRequest.class)))
        .thenReturn(GetItemResponse.builder().item(item(ID, "transcoder")).build());
    assertNull(directory(db).get(ID).orElseThrow().getName(), "no name");
  }

  @Test
  void renamesOnlyAnExistingDeviceAndTouchesOnlyItsName() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    when(db.updateItem(any(UpdateItemRequest.class)))
        .thenReturn(UpdateItemResponse.builder().build());
    when(db.getItem(any(GetItemRequest.class)))
        .thenReturn(GetItemResponse.builder().item(named(ID, "Backpack")).build());
    assertEquals("Backpack", directory(db).rename(ID, "Backpack").orElseThrow().getName());
    ArgumentCaptor<UpdateItemRequest> update = ArgumentCaptor.forClass(UpdateItemRequest.class);
    verify(db).updateItem(update.capture());
    UpdateItemRequest set = update.getValue();
    assertEquals("devices", set.tableName());
    assertEquals(ID, set.key().get("deviceId").s());
    assertEquals("SET #name = :name, updatedAt = :now", set.updateExpression());
    assertEquals("attribute_exists(deviceId)", set.conditionExpression());
    assertEquals("Backpack", set.expressionAttributeValues().get(":name").s());
    assertEquals(NOW.toString(), set.expressionAttributeValues().get(":now").s());
    assertFalse(set.updateExpression().contains("pin"));
  }

  @Test
  void removesTheName() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    when(db.updateItem(any(UpdateItemRequest.class)))
        .thenReturn(UpdateItemResponse.builder().build());
    when(db.getItem(any(GetItemRequest.class)))
        .thenReturn(GetItemResponse.builder().item(item(ID, "transcoder")).build());
    assertNull(directory(db).rename(ID, null).orElseThrow().getName());
    ArgumentCaptor<UpdateItemRequest> update = ArgumentCaptor.forClass(UpdateItemRequest.class);
    verify(db).updateItem(update.capture());
    assertEquals("SET updatedAt = :now REMOVE #name", update.getValue().updateExpression());
    assertFalse(update.getValue().expressionAttributeValues().containsKey(":name"));
  }

  @Test
  void renamingMissingDeviceIsNone() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    when(db.updateItem(any(UpdateItemRequest.class)))
        .thenThrow(ConditionalCheckFailedException.builder().message("no").build());
    assertTrue(directory(db).rename(ID, "Backpack").isEmpty());
    assertTrue(directory(db).rename(ID, null).isEmpty());
  }

  @Test
  void refusesTokensItDidntMake() {
    assertEquals(ID, DeviceDirectory.decodeToken(DeviceDirectory.encodeToken(ID)));
    assertThrows(ValidationException.class, () -> DeviceDirectory.decodeToken("%%%"));
    assertThrows(
        ValidationException.class,
        () -> DeviceDirectory.decodeToken(DeviceDirectory.encodeToken("d-short")));
  }
}
