package tv.kenley.helios.cloud.admin;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;
import tv.kenley.helios.cloud.common.LocationHistoryTable;

/**
 * Deletes a device's location history (LLD 17, section 8.1: DeleteDevice deletes it with the
 * device, owner 2026-12-31): every item under its partition, by key, 25 to a batch.
 */
final class LocationHistoryPurge {
  /** DynamoDB's most writes in one BatchWriteItem. */
  static final int BATCH = 25;

  /** How often a batch's unprocessed deletes are sent again before giving up. */
  static final int ATTEMPTS = 5;

  /** The wait before the first resend of unprocessed deletes; it doubles each time. */
  static final long FIRST_WAIT_MS = 50;

  /** Waits between resends; {@code Thread::sleep} in the Lambda. */
  interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  private final DynamoDbClient db;
  private final String table;
  private final Sleeper sleeper;

  LocationHistoryPurge(DynamoDbClient db, String table, Sleeper sleeper) {
    this.db = db;
    this.table = table;
    this.sleeper = sleeper;
  }

  /**
   * Deletes every fix of {@code deviceId}.
   *
   * @return how many items it deleted
   * @throws IllegalStateException if DynamoDB kept leaving deletes unprocessed
   */
  int purge(String deviceId) {
    int deleted = 0;
    Map<String, AttributeValue> start = null;
    do {
      QueryResponse page =
          db.query(
              QueryRequest.builder()
                  .tableName(table)
                  .keyConditionExpression("#pk = :pk")
                  .expressionAttributeNames(
                      Map.of("#pk", LocationHistoryTable.PK, "#sk", LocationHistoryTable.SK))
                  .expressionAttributeValues(
                      Map.of(":pk", AttributeValue.fromS(LocationHistoryTable.deviceKey(deviceId))))
                  .projectionExpression("#pk, #sk")
                  .consistentRead(true)
                  .exclusiveStartKey(start)
                  .build());
      List<Map<String, AttributeValue>> keys = page.items();
      for (int from = 0; from < keys.size(); from += BATCH) {
        deleted += delete(keys.subList(from, Math.min(from + BATCH, keys.size())));
      }
      start = page.hasLastEvaluatedKey() ? page.lastEvaluatedKey() : null;
    } while (start != null && !start.isEmpty());
    return deleted;
  }

  private int delete(List<Map<String, AttributeValue>> keys) {
    List<WriteRequest> pending = new ArrayList<>();
    for (Map<String, AttributeValue> key : keys) {
      pending.add(
          WriteRequest.builder()
              .deleteRequest(
                  DeleteRequest.builder()
                      .key(
                          Map.of(
                              LocationHistoryTable.PK, key.get(LocationHistoryTable.PK),
                              LocationHistoryTable.SK, key.get(LocationHistoryTable.SK)))
                      .build())
              .build());
    }
    for (int attempt = 0; attempt < ATTEMPTS && !pending.isEmpty(); attempt++) {
      if (attempt > 0) {
        pause(FIRST_WAIT_MS << (attempt - 1));
      }
      Map<String, List<WriteRequest>> unprocessed =
          db.batchWriteItem(
                  BatchWriteItemRequest.builder().requestItems(Map.of(table, pending)).build())
              .unprocessedItems();
      pending = unprocessed == null ? List.of() : unprocessed.getOrDefault(table, List.of());
    }
    if (!pending.isEmpty()) {
      throw new IllegalStateException(
          pending.size() + " location history deletes left unprocessed");
    }
    return keys.size();
  }

  private void pause(long millis) {
    try {
      sleeper.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while deleting location history", e);
    }
  }
}
