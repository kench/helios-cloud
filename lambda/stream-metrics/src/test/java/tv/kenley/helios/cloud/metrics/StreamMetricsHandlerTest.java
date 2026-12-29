package tv.kenley.helios.cloud.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StreamMetricsHandlerTest {
  final Aggregator aggregator = mock(Aggregator.class);
  final List<String> errors = new ArrayList<>();
  final StreamMetricsHandler handler = new StreamMetricsHandler(aggregator, errors::add);

  static SQSEvent.SQSMessage message(String id, String body) {
    SQSEvent.SQSMessage message = new SQSEvent.SQSMessage();
    message.setMessageId(id);
    message.setBody(body);
    return message;
  }

  @Test
  void reportsOnlyTheMessagesToRetry() {
    when(aggregator.handle("m-1", "a")).thenReturn(Aggregator.Result.STORED);
    when(aggregator.handle("m-2", "b")).thenThrow(new IllegalStateException("throttled"));
    when(aggregator.handle("m-3", "")).thenReturn(Aggregator.Result.DROPPED);
    SQSEvent event = new SQSEvent();
    event.setRecords(List.of(message("m-1", "a"), message("m-2", "b"), message("m-3", null)));

    SQSBatchResponse response = handler.handleRequest(event, null);

    assertEquals(
        List.of("m-2"),
        response.getBatchItemFailures().stream()
            .map(SQSBatchResponse.BatchItemFailure::getItemIdentifier)
            .toList());
    assertEquals(1, errors.size());
    assertTrue(errors.getFirst().contains("m-2"), errors.getFirst());
  }

  @Test
  void handlesAnEmptyEvent() {
    assertTrue(handler.handleRequest(new SQSEvent(), null).getBatchItemFailures().isEmpty());
  }

  @Test
  void needsItsTables() {
    assertThrows(
        IllegalArgumentException.class,
        () -> StreamMetricsHandler.fromEnvironment(Map.of("DEVICES_TABLE", "Devices")));
    assertThrows(
        IllegalArgumentException.class,
        () -> StreamMetricsHandler.fromEnvironment(Map.of("METRICS_TABLE", " ")));
  }
}
