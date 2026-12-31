package tv.kenley.helios.cloud.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ReturnValue;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse;
import tv.kenley.helios.cloud.model.DeviceStatus;

@ExtendWith(MockitoExtension.class)
final class AdminStoreTest {
  private static final AdminStore.Tables TABLES = new AdminStore.Tables("devices", "mac_index");
  private static final String ID = "d-01JD5VZ6R1H8P3S0W2Y4A6C8E0";
  private static final List<String> MACS = List.of("00:d0:93:4a:ba:ae", "00:d0:93:4a:ba:af");

  @Mock private DynamoDbClient db;
  @Captor private ArgumentCaptor<TransactWriteItemsRequest> transaction;
  @Captor private ArgumentCaptor<UpdateItemRequest> update;

  private AdminStore store() {
    return new AdminStore(db, TABLES);
  }

  private static TransactionCanceledException cancelled(String... codes) {
    return TransactionCanceledException.builder()
        .message("cancelled")
        .cancellationReasons(
            java.util.Arrays.stream(codes)
                .map(code -> CancellationReason.builder().code(code).build())
                .toList())
        .build();
  }

  @Test
  void looksUpThingNamesInTheIndex() {
    ArgumentCaptor<QueryRequest> query = ArgumentCaptor.forClass(QueryRequest.class);
    when(db.query(query.capture())).thenReturn(QueryResponse.builder().count(1).build());

    assertTrue(store().thingNameTaken("t-1"));
    assertEquals(AdminStore.THING_NAME_INDEX, query.getValue().indexName());
    assertEquals("thingName = :thingName", query.getValue().keyConditionExpression());
  }

  @Test
  void createsTheRecordAndItsMacsInOneTransaction() throws Exception {
    when(db.transactWriteItems(transaction.capture()))
        .thenReturn(TransactWriteItemsResponse.builder().build());

    store().create(Map.of("deviceId", AttributeValue.fromS(ID)), MACS);

    var items = transaction.getValue().transactItems();
    assertEquals(3, items.size());
    assertEquals("devices", items.get(0).put().tableName());
    assertEquals("attribute_not_exists(deviceId)", items.get(0).put().conditionExpression());
    assertEquals("mac_index", items.get(1).put().tableName());
    assertEquals("attribute_not_exists(mac)", items.get(1).put().conditionExpression());
    assertEquals(ID, items.get(2).put().item().get("deviceId").s());
    assertEquals(MACS.get(1), items.get(2).put().item().get("mac").s());
  }

  @Test
  void reportsWhichMacsAreTaken() {
    when(db.transactWriteItems(any(TransactWriteItemsRequest.class)))
        .thenThrow(cancelled("None", "None", "ConditionalCheckFailed"));

    AdminStore.MacConflict e =
        assertThrows(
            AdminStore.MacConflict.class,
            () -> store().create(Map.of("deviceId", AttributeValue.fromS(ID)), MACS));

    assertEquals(List.of(MACS.get(1)), e.macs());
  }

  @Test
  void otherCancellationsAreRethrown() {
    TransactionCanceledException conflict = cancelled("TransactionConflict", "None", "None");
    when(db.transactWriteItems(any(TransactWriteItemsRequest.class))).thenThrow(conflict);

    assertSame(
        conflict,
        assertThrows(
            TransactionCanceledException.class,
            () -> store().create(Map.of("deviceId", AttributeValue.fromS(ID)), MACS)));
  }

  @Test
  void getsRecordConsistently() {
    ArgumentCaptor<GetItemRequest> get = ArgumentCaptor.forClass(GetItemRequest.class);
    when(db.getItem(get.capture()))
        .thenReturn(
            GetItemResponse.builder().item(Map.of("deviceId", AttributeValue.fromS(ID))).build())
        .thenReturn(GetItemResponse.builder().build());

    assertTrue(store().get(ID).isPresent());
    assertTrue(store().get(ID).isEmpty());
    assertTrue(get.getValue().consistentRead());
  }

  @Test
  void disablingKeepsTheFirstDisabledAtAndSetsTheReason() {
    when(db.updateItem(update.capture()))
        .thenReturn(
            UpdateItemResponse.builder()
                .attributes(Map.of("deviceId", AttributeValue.fromS(ID)))
                .build());

    assertTrue(
        store()
            .setStatus(ID, DeviceStatus.DISABLED, Optional.of("lost"), DeviceItemsTest.NOW)
            .isPresent());

    UpdateItemRequest request = update.getValue();
    assertTrue(request.updateExpression().contains("disabledAt = if_not_exists(disabledAt, :now)"));
    assertTrue(request.updateExpression().contains("disabledReason = :reason"));
    assertEquals("lost", request.expressionAttributeValues().get(":reason").s());
    assertEquals("attribute_exists(deviceId)", request.conditionExpression());
    assertEquals(ReturnValue.ALL_NEW, request.returnValues());
  }

  @Test
  void disablingWithoutReasonClearsTheOldOne() {
    when(db.updateItem(update.capture())).thenReturn(UpdateItemResponse.builder().build());

    store().setStatus(ID, DeviceStatus.DISABLED, Optional.empty(), DeviceItemsTest.NOW);

    assertTrue(update.getValue().updateExpression().endsWith("REMOVE disabledReason"));
  }

  @Test
  void enablingClearsTheDisabledFields() {
    when(db.updateItem(update.capture())).thenReturn(UpdateItemResponse.builder().build());

    store().setStatus(ID, DeviceStatus.ACTIVE, Optional.of("ignored"), DeviceItemsTest.NOW);

    assertTrue(update.getValue().updateExpression().endsWith("REMOVE disabledAt, disabledReason"));
    assertFalse(update.getValue().expressionAttributeValues().containsKey(":reason"));
  }

  @Test
  void replacesTheAccessMap() {
    when(db.updateItem(update.capture()))
        .thenReturn(
            UpdateItemResponse.builder()
                .attributes(Map.of("deviceId", AttributeValue.fromS(ID)))
                .build());

    assertTrue(
        store()
            .setAccess(
                ID, Map.of("01900000-0000-7000-8000-00000000000c", "write"), DeviceItemsTest.NOW)
            .isPresent());

    UpdateItemRequest request = update.getValue();
    assertEquals("SET #access = :access, updatedAt = :now", request.updateExpression());
    assertEquals(
        Map.of("01900000-0000-7000-8000-00000000000c", AttributeValue.fromS("write")),
        request.expressionAttributeValues().get(":access").m());
    assertEquals("access", request.expressionAttributeNames().get("#access"));
    assertEquals("attribute_exists(deviceId)", request.conditionExpression());
    assertEquals(ReturnValue.ALL_NEW, request.returnValues());
  }

  @Test
  void anEmptyAccessMapRemovesIt() {
    when(db.updateItem(update.capture())).thenReturn(UpdateItemResponse.builder().build());

    store().setAccess(ID, Map.of(), DeviceItemsTest.NOW);

    assertEquals("SET updatedAt = :now REMOVE #access", update.getValue().updateExpression());
    assertFalse(update.getValue().expressionAttributeValues().containsKey(":access"));
  }

  @Test
  void settingAccessOfMissingRecordIsEmpty() {
    when(db.updateItem(any(UpdateItemRequest.class)))
        .thenThrow(ConditionalCheckFailedException.builder().message("missing").build());

    assertTrue(store().setAccess(ID, Map.of(), DeviceItemsTest.NOW).isEmpty());
  }

  @Test
  void settingStatusOfMissingRecordIsEmpty() {
    when(db.updateItem(any(UpdateItemRequest.class)))
        .thenThrow(ConditionalCheckFailedException.builder().message("missing").build());

    assertTrue(
        store()
            .setStatus(ID, DeviceStatus.ACTIVE, Optional.empty(), DeviceItemsTest.NOW)
            .isEmpty());
  }

  @Test
  void deletesTheRecordAndItsMacsOnlyWhileDisabled() throws Exception {
    when(db.transactWriteItems(transaction.capture()))
        .thenReturn(TransactWriteItemsResponse.builder().build());

    store().delete(ID, MACS);

    var items = transaction.getValue().transactItems();
    assertEquals(3, items.size());
    assertEquals("#status = :disabled", items.get(0).delete().conditionExpression());
    assertEquals("deviceId = :deviceId", items.get(1).delete().conditionExpression());
    assertEquals(MACS.get(1), items.get(2).delete().key().get("mac").s());
  }

  @Test
  void deletingReenabledRecordFails() {
    when(db.transactWriteItems(any(TransactWriteItemsRequest.class)))
        .thenThrow(cancelled("ConditionalCheckFailed", "None", "None"));

    assertThrows(AdminStore.NotDisabled.class, () -> store().delete(ID, MACS));
  }

  @Test
  void otherDeleteFailuresAreRethrown() {
    when(db.transactWriteItems(any(TransactWriteItemsRequest.class)))
        .thenThrow(cancelled("None", "ConditionalCheckFailed", "None"));

    assertThrows(TransactionCanceledException.class, () -> store().delete(ID, MACS));
  }

  @Test
  void setsThePinOnlyOnAnExistingRecord() {
    when(db.updateItem(update.capture())).thenReturn(UpdateItemResponse.builder().build());

    assertTrue(store().setPin(ID, DeviceItemsTest.PIN, DeviceItemsTest.NOW));

    UpdateItemRequest request = update.getValue();
    assertEquals("SET pin = :pin, updatedAt = :now", request.updateExpression());
    assertEquals(DeviceItemsTest.PIN, request.expressionAttributeValues().get(":pin").s());
    assertEquals("attribute_exists(deviceId)", request.conditionExpression());

    when(db.updateItem(any(UpdateItemRequest.class)))
        .thenThrow(ConditionalCheckFailedException.builder().message("missing").build());
    assertFalse(store().setPin(ID, DeviceItemsTest.PIN, DeviceItemsTest.NOW));
  }

  @Test
  void replacesTheChallengeKeyKeepingRequired() {
    when(db.updateItem(update.capture()))
        .thenReturn(
            UpdateItemResponse.builder()
                .attributes(Map.of("deviceId", AttributeValue.fromS(ID)))
                .build());

    assertTrue(store().setChallengeKey(ID, "PEM", "ab", DeviceItemsTest.NOW).isPresent());

    UpdateItemRequest request = update.getValue();
    assertTrue(request.updateExpression().contains("challenge.publicKeyPem = :pem"));
    assertTrue(request.updateExpression().contains("challenge.keyFingerprint = :fingerprint"));
    assertFalse(request.updateExpression().contains("required"), "required is left as it is");
    assertEquals(ReturnValue.ALL_NEW, request.returnValues());

    when(db.updateItem(any(UpdateItemRequest.class)))
        .thenThrow(ConditionalCheckFailedException.builder().message("missing").build());
    assertTrue(store().setChallengeKey(ID, "PEM", "ab", DeviceItemsTest.NOW).isEmpty());
  }

  @Test
  void updatesTheRecordAndMovesItsMacsInOneTransaction() throws Exception {
    ArgumentCaptor<TransactWriteItemsRequest> transaction =
        ArgumentCaptor.forClass(TransactWriteItemsRequest.class);
    when(db.transactWriteItems(transaction.capture()))
        .thenReturn(TransactWriteItemsResponse.builder().build());

    store()
        .update(
            ID,
            Map.of(
                "macs", DeviceItems.macs(List.of("aa:aa:aa:aa:aa:aa", "bb:bb:bb:bb:bb:bb")),
                "challenge.required", AttributeValue.fromBool(true)),
            List.of("cc:cc:cc:cc:cc:cc", "aa:aa:aa:aa:aa:aa"),
            List.of("bb:bb:bb:bb:bb:bb"),
            List.of("cc:cc:cc:cc:cc:cc"));

    List<TransactWriteItem> items = transaction.getValue().transactItems();
    assertEquals(3, items.size());
    Update update = items.getFirst().update();
    assertTrue(update.updateExpression().startsWith("SET "), update.updateExpression());
    assertTrue(update.expressionAttributeNames().containsValue("challenge"));
    assertTrue(update.expressionAttributeNames().containsValue("required"));
    assertEquals(
        "attribute_exists(deviceId) AND #macs = :expectedMacs", update.conditionExpression());
    assertEquals(
        List.of("cc:cc:cc:cc:cc:cc", "aa:aa:aa:aa:aa:aa"),
        update.expressionAttributeValues().get(":expectedMacs").l().stream()
            .map(AttributeValue::s)
            .toList(),
        "the record's MACs as read, in their order");
    assertEquals("bb:bb:bb:bb:bb:bb", items.get(1).put().item().get("mac").s());
    assertEquals("attribute_not_exists(mac)", items.get(1).put().conditionExpression());
    assertEquals("cc:cc:cc:cc:cc:cc", items.get(2).delete().key().get("mac").s());
    assertEquals("deviceId = :deviceId", items.get(2).delete().conditionExpression());
  }

  @Test
  void anUpdateReportsTakenMacsAndRecordsThatChanged() {
    when(db.transactWriteItems(any(TransactWriteItemsRequest.class)))
        .thenThrow(
            canceled("None", "ConditionalCheckFailed"),
            canceled("ConditionalCheckFailed", "None"),
            canceled("None", "None"));

    AdminStore.MacConflict taken =
        assertThrows(
            AdminStore.MacConflict.class,
            () -> store().update(ID, Map.of(), List.of(), List.of("00:d0:93:4a:ba:ae"), List.of()));
    assertEquals(List.of("00:d0:93:4a:ba:ae"), taken.macs());
    assertThrows(
        AdminStore.Changed.class,
        () -> store().update(ID, Map.of(), List.of(), List.of("00:d0:93:4a:ba:ae"), List.of()));
    assertThrows(
        TransactionCanceledException.class,
        () -> store().update(ID, Map.of(), List.of(), List.of("00:d0:93:4a:ba:ae"), List.of()));
  }

  private static TransactionCanceledException canceled(String... codes) {
    return TransactionCanceledException.builder()
        .message("canceled")
        .cancellationReasons(
            java.util.Arrays.stream(codes)
                .map(code -> CancellationReason.builder().code(code).build())
                .toList())
        .build();
  }
}
