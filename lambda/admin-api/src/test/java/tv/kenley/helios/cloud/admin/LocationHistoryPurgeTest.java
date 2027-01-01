package tv.kenley.helios.cloud.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.DeleteRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

class LocationHistoryPurgeTest {
  static final String ID = "d-01JD5VZ6R1H8P3S0W2Y4A6C8E0";

  final DynamoDbClient db = mock(DynamoDbClient.class);
  final List<Long> waits = new ArrayList<>();
  final LocationHistoryPurge purge = new LocationHistoryPurge(db, "Locations", waits::add);

  static Map<String, AttributeValue> key(int i) {
    return Map.of(
        "pk",
        AttributeValue.fromS("DEVICE#" + ID),
        "sk",
        AttributeValue.fromS(String.format("T#2026-12-31T20:%02d:00.000Z", i % 60)));
  }

  static List<Map<String, AttributeValue>> keys(int from, int to) {
    return IntStream.range(from, to).mapToObj(LocationHistoryPurgeTest::key).toList();
  }

  static BatchWriteItemResponse done() {
    return BatchWriteItemResponse.builder().build();
  }

  @Test
  void deletesEveryPageInBatchesOf25() {
    when(db.query(any(QueryRequest.class)))
        .thenReturn(
            QueryResponse.builder().items(keys(0, 30)).lastEvaluatedKey(key(29)).build(),
            QueryResponse.builder().items(keys(30, 40)).build());
    when(db.batchWriteItem(any(BatchWriteItemRequest.class))).thenReturn(done());

    assertEquals(40, purge.purge(ID));

    ArgumentCaptor<QueryRequest> queries = ArgumentCaptor.forClass(QueryRequest.class);
    verify(db, times(2)).query(queries.capture());
    QueryRequest first = queries.getAllValues().get(0);
    assertEquals("Locations", first.tableName());
    assertEquals("#pk = :pk", first.keyConditionExpression());
    assertEquals(
        AttributeValue.fromS("DEVICE#" + ID), first.expressionAttributeValues().get(":pk"));
    assertEquals("#pk, #sk", first.projectionExpression());
    assertTrue(first.consistentRead());
    assertEquals(key(29), queries.getAllValues().get(1).exclusiveStartKey());

    ArgumentCaptor<BatchWriteItemRequest> batches =
        ArgumentCaptor.forClass(BatchWriteItemRequest.class);
    verify(db, times(3)).batchWriteItem(batches.capture());
    assertEquals(
        List.of(25, 5, 10),
        batches.getAllValues().stream()
            .map(batch -> batch.requestItems().get("Locations").size())
            .toList());
    WriteRequest delete = batches.getAllValues().get(0).requestItems().get("Locations").get(0);
    assertEquals(key(0), delete.deleteRequest().key());
    assertTrue(waits.isEmpty());
  }

  @Test
  void deletesNothingWithoutHistory() {
    when(db.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder().build());

    assertEquals(0, purge.purge(ID));
    verify(db, never()).batchWriteItem(any(BatchWriteItemRequest.class));
  }

  @Test
  void resendsUnprocessedDeletesWithBackoff() {
    when(db.query(any(QueryRequest.class)))
        .thenReturn(QueryResponse.builder().items(keys(0, 2)).build());
    List<WriteRequest> left =
        List.of(
            WriteRequest.builder()
                .deleteRequest(DeleteRequest.builder().key(key(1)).build())
                .build());
    when(db.batchWriteItem(any(BatchWriteItemRequest.class)))
        .thenReturn(
            BatchWriteItemResponse.builder().unprocessedItems(Map.of("Locations", left)).build(),
            BatchWriteItemResponse.builder().unprocessedItems(Map.of("Locations", left)).build(),
            done());

    assertEquals(2, purge.purge(ID));
    assertEquals(List.of(50L, 100L), waits);
  }

  @Test
  void givesUpWhenDeletesStayUnprocessed() {
    when(db.query(any(QueryRequest.class)))
        .thenReturn(QueryResponse.builder().items(keys(0, 1)).build());
    List<WriteRequest> left =
        List.of(
            WriteRequest.builder()
                .deleteRequest(DeleteRequest.builder().key(key(0)).build())
                .build());
    when(db.batchWriteItem(any(BatchWriteItemRequest.class)))
        .thenReturn(
            BatchWriteItemResponse.builder().unprocessedItems(Map.of("Locations", left)).build());

    assertThrows(IllegalStateException.class, () -> purge.purge(ID));
    verify(db, times(LocationHistoryPurge.ATTEMPTS))
        .batchWriteItem(any(BatchWriteItemRequest.class));
    assertEquals(List.of(50L, 100L, 200L, 400L), waits);
  }

  @Test
  void stopsWhenInterrupted() {
    LocationHistoryPurge interrupted =
        new LocationHistoryPurge(
            db,
            "Locations",
            millis -> {
              throw new InterruptedException();
            });
    when(db.query(any(QueryRequest.class)))
        .thenReturn(QueryResponse.builder().items(keys(0, 1)).build());
    List<WriteRequest> left =
        List.of(
            WriteRequest.builder()
                .deleteRequest(DeleteRequest.builder().key(key(0)).build())
                .build());
    when(db.batchWriteItem(any(BatchWriteItemRequest.class)))
        .thenReturn(
            BatchWriteItemResponse.builder().unprocessedItems(Map.of("Locations", left)).build());

    assertThrows(IllegalStateException.class, () -> interrupted.purge(ID));
    assertTrue(Thread.interrupted(), "the interrupt is kept");
  }
}
