package tv.kenley.helios.cloud.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import tv.kenley.helios.cloud.common.SessionRecord;
import tv.kenley.helios.cloud.common.StreamMetricsTable;

class MetricsStoreTest {
  static final String DEVICE = AggregatorTest.DEVICE;
  static final String SUMMARY =
      StreamMetricsTable.sessionsKey(DEVICE, "pocket")
          + "|"
          + StreamMetricsTable.sessionSortKey(Vectors.SESSION);

  final FakeTable table = new FakeTable();
  final MetricsStore store = new MetricsStore(table, "StreamMetrics");

  @Test
  void addsWindowsAgainWhenTheSummaryChangedUnderThem() {
    store.store(DEVICE, MetricsEvent.parse(Vectors.window(0)));
    // Another Lambda adds window 1 between this one's read and its write.
    MetricsEvent other = MetricsEvent.parse(Vectors.window(1));
    MetricsStore concurrent = new MetricsStore(table, "StreamMetrics");
    table.beforeTransaction =
        () -> {
          table.beforeTransaction = () -> {};
          concurrent.store(DEVICE, other);
        };

    assertEquals(
        MetricsStore.Outcome.STORED, store.store(DEVICE, MetricsEvent.parse(Vectors.window(2))));

    SessionRecord session = SessionRecord.fromItem(table.items.get(SUMMARY));
    assertEquals(3, session.windowsReceived());
    assertEquals(3, session.version());
  }

  @Test
  void givesUpWhenTheSummaryKeepsChanging() {
    store.store(DEVICE, MetricsEvent.parse(Vectors.window(0)));
    table.beforeTransaction =
        () -> {
          Map<String, AttributeValue> summary = new java.util.HashMap<>(table.items.get(SUMMARY));
          long version = Long.parseLong(summary.get(SessionRecord.VERSION).n());
          summary.put(SessionRecord.VERSION, AttributeValue.fromN(Long.toString(version + 1)));
          table.items.put(SUMMARY, summary);
        };

    MetricsEvent event = MetricsEvent.parse(Vectors.window(1));
    assertThrows(IllegalStateException.class, () -> store.store(DEVICE, event));
    assertEquals(1 + MetricsStore.ATTEMPTS, table.transactions);
  }

  @Test
  void rethrowsOtherCancellations() {
    FakeTable throttled =
        new FakeTable() {
          @Override
          public TransactWriteItemsResponse transactWriteItems(TransactWriteItemsRequest request) {
            throw TransactionCanceledException.builder()
                .cancellationReasons(
                    List.of(
                        CancellationReason.builder().code("None").build(),
                        CancellationReason.builder().code("ThrottlingError").build()))
                .build();
          }
        };
    MetricsEvent event = MetricsEvent.parse(Vectors.window(0));

    assertThrows(
        TransactionCanceledException.class,
        () -> new MetricsStore(throttled, "StreamMetrics").store(DEVICE, event));
  }
}
