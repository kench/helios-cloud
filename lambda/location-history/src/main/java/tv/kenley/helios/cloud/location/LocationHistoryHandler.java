package tv.kenley.helios.cloud.location;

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
 * The Lambda entry point for the {@code location-history} queue (LLD 17, section 2), with partial
 * batch responses ({@code ReportBatchItemFailures}): a message that failed for a reason a retry can
 * fix is reported, and SQS delivers it again (after 5 receives, to the dead-letter queue); every
 * other message, stored or dropped, is done. Its handler string is {@code
 * tv.kenley.helios.cloud.location.LocationHistoryHandler::handleRequest}; it reads {@code
 * DEVICES_TABLE} and {@code LOCATION_TABLE} from the environment.
 */
public final class LocationHistoryHandler implements RequestHandler<SQSEvent, SQSBatchResponse> {
  /**
   * Devices are looked up for each fix, not remembered: a device deleted (DeleteDevice purges its
   * history) gets no new fixes stored from a lookup made before. Fixes come at most every 10 s per
   * device.
   */
  static final Duration REMEMBER_DEVICES = Duration.ZERO;

  private final LocationRecorder recorder;
  private final Consumer<String> errorLog;

  /** The handler Lambda creates once per execution environment, configured from the environment. */
  public LocationHistoryHandler() {
    this(fromEnvironment(System.getenv()), System.err::println);
  }

  LocationHistoryHandler(LocationRecorder recorder, Consumer<String> errorLog) {
    this.recorder = recorder;
    this.errorLog = errorLog;
  }

  @Override
  public SQSBatchResponse handleRequest(SQSEvent event, Context context) {
    List<SQSBatchResponse.BatchItemFailure> failures = new ArrayList<>();
    List<SQSEvent.SQSMessage> messages =
        event.getRecords() == null ? List.of() : event.getRecords();
    for (SQSEvent.SQSMessage message : messages) {
      try {
        recorder.handle(message.getMessageId(), message.getBody() == null ? "" : message.getBody());
      } catch (RuntimeException e) {
        errorLog.accept("location-history " + message.getMessageId() + " failed: " + e);
        failures.add(new SQSBatchResponse.BatchItemFailure(message.getMessageId()));
      }
    }
    return new SQSBatchResponse(failures);
  }

  static LocationRecorder fromEnvironment(Map<String, String> env) {
    String devices = required(env, "DEVICES_TABLE");
    String locations = required(env, "LOCATION_TABLE");
    DynamoDbClient db =
        DynamoDbClient.builder().httpClient(UrlConnectionHttpClient.create()).build();
    return new LocationRecorder(
        new DeviceLookup(db, devices, Clock.systemUTC(), REMEMBER_DEVICES),
        db,
        locations,
        System.out::println);
  }

  static String required(Map<String, String> env, String name) {
    String value = env.get(name);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must be set");
    }
    return value;
  }
}
