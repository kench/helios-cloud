package tv.kenley.helios.cloud.metrics;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import tv.kenley.helios.cloud.common.SessionRecord;
import tv.kenley.helios.cloud.common.StreamMetricsTable;
import tv.kenley.helios.cloud.events.model.StreamMetricsInput;

/**
 * Writes windows and session summaries to the {@code StreamMetrics} table (LLD 15, section 5.5).
 *
 * <p>Each window is written once: the window item (key session and seq) and its session's summary
 * go in one transaction, the window only if it isn't there yet and the summary only if it hasn't
 * changed since it was read (its {@code version}). A duplicate (QoS 1, or SQS's at-least-once
 * delivery) fails the first condition and changes nothing, so it's never counted twice; a
 * concurrent write to the same session fails the second, and the window is added again to the
 * summary as it is now.
 */
final class MetricsStore {
  /** How often a write is tried against a summary that keeps changing under it. */
  static final int ATTEMPTS = 5;

  /** What became of a window. */
  enum Outcome {
    /** Stored and added to its session. */
    STORED,
    /** Already stored: nothing changed. */
    DUPLICATE
  }

  private final DynamoDbClient db;
  private final String table;

  MetricsStore(DynamoDbClient db, String table) {
    this.db = db;
    this.table = table;
  }

  /**
   * Stores {@code event}'s window for the device {@code deviceId} and adds it to its session.
   *
   * @throws IllegalStateException if the summary changed under every attempt (the message is then
   *     retried from the queue)
   */
  Outcome store(String deviceId, MetricsEvent event) {
    StreamMetricsInput window = event.event();
    Map<String, AttributeValue> summaryKey =
        Map.of(
            StreamMetricsTable.PK,
            AttributeValue.fromS(StreamMetricsTable.sessionsKey(deviceId, window.getStreamId())),
            StreamMetricsTable.SK,
            AttributeValue.fromS(StreamMetricsTable.sessionSortKey(window.getSessionId())));
    Put windowPut =
        Put.builder()
            .tableName(table)
            .item(windowItem(deviceId, event))
            .conditionExpression("attribute_not_exists(pk)")
            .build();
    for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
      Map<String, AttributeValue> found =
          db.getItem(
                  GetItemRequest.builder()
                      .tableName(table)
                      .key(summaryKey)
                      .consistentRead(true)
                      .build())
              .item();
      SessionRecord current =
          found == null || found.isEmpty() ? null : SessionRecord.fromItem(found);
      SessionRecord next = Sessions.add(current, deviceId, window);
      Put.Builder summaryPut = Put.builder().tableName(table).item(next.toItem());
      if (current == null) {
        summaryPut.conditionExpression("attribute_not_exists(pk)");
      } else {
        summaryPut
            .conditionExpression("#version = :version")
            .expressionAttributeNames(Map.of("#version", SessionRecord.VERSION))
            .expressionAttributeValues(
                Map.of(":version", AttributeValue.fromN(Long.toString(current.version()))));
      }
      try {
        db.transactWriteItems(
            TransactWriteItemsRequest.builder()
                .transactItems(
                    TransactWriteItem.builder().put(windowPut).build(),
                    TransactWriteItem.builder().put(summaryPut.build()).build())
                .build());
        return Outcome.STORED;
      } catch (TransactionCanceledException e) {
        List<CancellationReason> reasons = e.cancellationReasons();
        if (failedCondition(reasons, 0)) {
          return Outcome.DUPLICATE;
        }
        if (!failedCondition(reasons, 1)) {
          throw e;
        }
      }
    }
    throw new IllegalStateException(
        "session " + window.getSessionId() + " kept changing: window " + window.getSeq());
  }

  private static boolean failedCondition(List<CancellationReason> reasons, int index) {
    return reasons != null
        && reasons.size() > index
        && "ConditionalCheckFailed".equals(reasons.get(index).code());
  }

  private Map<String, AttributeValue> windowItem(String deviceId, MetricsEvent event) {
    StreamMetricsInput window = event.event();
    Instant start = window.getWindow().getStart();
    Map<String, AttributeValue> item = new HashMap<>();
    item.put(
        StreamMetricsTable.PK,
        AttributeValue.fromS(StreamMetricsTable.windowsKey(window.getSessionId())));
    item.put(
        StreamMetricsTable.SK,
        AttributeValue.fromS(StreamMetricsTable.windowSortKey(window.getSeq())));
    item.put(StreamMetricsTable.WINDOW_DEVICE, AttributeValue.fromS(deviceId));
    item.put(StreamMetricsTable.WINDOW_STREAM, AttributeValue.fromS(window.getStreamId()));
    item.put(StreamMetricsTable.WINDOW_SEQ, AttributeValue.fromN(Long.toString(window.getSeq())));
    item.put(StreamMetricsTable.WINDOW_START, AttributeValue.fromS(start.toString()));
    item.put(
        StreamMetricsTable.WINDOW_RECEIVED_AT, AttributeValue.fromS(event.receivedAt().toString()));
    item.put(StreamMetricsTable.WINDOW_PAYLOAD, AttributeValue.fromS(event.payloadJson()));
    item.put(
        StreamMetricsTable.EXPIRES_AT,
        AttributeValue.fromN(
            Long.toString(start.plus(StreamMetricsTable.WINDOW_RETENTION).getEpochSecond())));
    return item;
  }
}
