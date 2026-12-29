package tv.kenley.helios.cloud.metrics;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

/**
 * An in-memory stand-in for the StreamMetrics table: GetItem and TransactWriteItems of puts, with
 * the two conditions {@link MetricsStore} uses ({@code attribute_not_exists(pk)} and {@code
 * #version = :version}), all or nothing as DynamoDB does.
 */
class FakeTable implements DynamoDbClient {
  final Map<String, Map<String, AttributeValue>> items = new TreeMap<>();

  /** Runs before each transaction is checked, to make a concurrent change. */
  Runnable beforeTransaction = () -> {};

  int transactions;

  static String key(Map<String, AttributeValue> item) {
    return item.get("pk").s() + "|" + item.get("sk").s();
  }

  @Override
  public GetItemResponse getItem(GetItemRequest request) {
    Map<String, AttributeValue> item = items.get(key(request.key()));
    return GetItemResponse.builder().item(item == null ? null : new HashMap<>(item)).build();
  }

  @Override
  public TransactWriteItemsResponse transactWriteItems(TransactWriteItemsRequest request) {
    transactions++;
    beforeTransaction.run();
    List<CancellationReason> reasons = new ArrayList<>();
    boolean failed = false;
    for (TransactWriteItem write : request.transactItems()) {
      Put put = write.put();
      boolean ok = holds(put);
      failed |= !ok;
      reasons.add(
          CancellationReason.builder().code(ok ? "None" : "ConditionalCheckFailed").build());
    }
    if (failed) {
      throw TransactionCanceledException.builder().cancellationReasons(reasons).build();
    }
    for (TransactWriteItem write : request.transactItems()) {
      items.put(key(write.put().item()), new HashMap<>(write.put().item()));
    }
    return TransactWriteItemsResponse.builder().build();
  }

  private boolean holds(Put put) {
    Map<String, AttributeValue> existing = items.get(key(put.item()));
    String condition = put.conditionExpression();
    if (condition == null) {
      return true;
    }
    return switch (condition) {
      case "attribute_not_exists(pk)" -> existing == null;
      case "#version = :version" ->
          existing != null
              && existing
                  .get(put.expressionAttributeNames().get("#version"))
                  .equals(put.expressionAttributeValues().get(":version"));
      default -> throw new IllegalArgumentException("unexpected condition " + condition);
    };
  }

  @Override
  public String serviceName() {
    return "dynamodb";
  }

  @Override
  public void close() {}
}
