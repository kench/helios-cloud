package tv.kenley.helios.cloud.metrics;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import tv.kenley.helios.cloud.common.DeviceLookup;

/**
 * The Lambda entry point for the {@code stream-metrics} queue (LLD 15, section 5.3), with partial
 * batch responses ({@code ReportBatchItemFailures}): a message that failed for a reason a retry can
 * fix is reported, and SQS delivers it again (after 5 receives, to the dead-letter queue); every
 * other message, stored or dropped, is done. Its handler string is {@code
 * tv.kenley.helios.cloud.metrics.StreamMetricsHandler::handleRequest}; it reads {@code
 * DEVICES_TABLE} and {@code METRICS_TABLE} from the environment.
 */
public final class StreamMetricsHandler implements RequestHandler<SQSEvent, SQSBatchResponse> {
  /** How long a device found is remembered: each sends a window every 10 s. */
  static final Duration REMEMBER_DEVICES = Duration.ofMinutes(10);

  private final Aggregator aggregator;
  private final Consumer<String> errorLog;

  /** The handler Lambda creates once per execution environment, configured from the environment. */
  public StreamMetricsHandler() {
    this(fromEnvironment(System.getenv()), System.err::println);
  }

  StreamMetricsHandler(Aggregator aggregator, Consumer<String> errorLog) {
    this.aggregator = aggregator;
    this.errorLog = errorLog;
  }

  @Override
  public SQSBatchResponse handleRequest(SQSEvent event, Context context) {
    List<SQSBatchResponse.BatchItemFailure> failures = new ArrayList<>();
    List<SQSEvent.SQSMessage> messages =
        event.getRecords() == null ? List.of() : event.getRecords();
    for (SQSEvent.SQSMessage message : messages) {
      try {
        aggregator.handle(
            message.getMessageId(), message.getBody() == null ? "" : message.getBody());
      } catch (RuntimeException e) {
        errorLog.accept("stream-metrics " + message.getMessageId() + " failed: " + e);
        failures.add(new SQSBatchResponse.BatchItemFailure(message.getMessageId()));
      }
    }
    return new SQSBatchResponse(failures);
  }

  static Aggregator fromEnvironment(Map<String, String> env) {
    String devices = required(env, "DEVICES_TABLE");
    String metrics = required(env, "METRICS_TABLE");
    DynamoDbClient db =
        DynamoDbClient.builder().httpClient(UrlConnectionHttpClient.create()).build();
    return new Aggregator(
        new DeviceLookup(db, devices, Clock.systemUTC(), REMEMBER_DEVICES),
        new MetricsStore(db, metrics),
        System.out::println,
        Clock.systemUTC());
  }

  static String required(Map<String, String> env, String name) {
    String value = env.get(name);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must be set");
    }
    return value;
  }
}
