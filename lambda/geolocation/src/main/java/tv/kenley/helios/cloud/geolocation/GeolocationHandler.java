package tv.kenley.helios.cloud.geolocation;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import java.net.URI;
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
 * The Lambda entry point for the {@code geolocation} queue (LLD 18, section 5.2), with partial
 * batch responses ({@code ReportBatchItemFailures}): a message that failed for a reason a retry can
 * fix (the provider or DynamoDB) is reported, and SQS delivers it again (after 5 receives, to the
 * dead-letter queue); every other message is done. Its handler string is {@code
 * tv.kenley.helios.cloud.geolocation.GeolocationHandler::handleRequest}; it reads {@code
 * DEVICES_TABLE}, {@code LOCATION_TABLE} and, optionally, {@code GEOLOCATE_URL} (BeaconDB's
 * geolocate endpoint when unset) from the environment.
 */
public final class GeolocationHandler implements RequestHandler<SQSEvent, SQSBatchResponse> {
  /**
   * Devices are looked up for each scan, as in the location history: a deleted device gets none.
   */
  static final Duration REMEMBER_DEVICES = Duration.ZERO;

  private final NetworkLocator locator;
  private final Consumer<String> errorLog;

  /** The handler Lambda creates once per execution environment, configured from the environment. */
  public GeolocationHandler() {
    this(fromEnvironment(System.getenv()), System.err::println);
  }

  GeolocationHandler(NetworkLocator locator, Consumer<String> errorLog) {
    this.locator = locator;
    this.errorLog = errorLog;
  }

  @Override
  public SQSBatchResponse handleRequest(SQSEvent event, Context context) {
    List<SQSBatchResponse.BatchItemFailure> failures = new ArrayList<>();
    List<SQSEvent.SQSMessage> messages =
        event.getRecords() == null ? List.of() : event.getRecords();
    for (SQSEvent.SQSMessage message : messages) {
      try {
        locator.handle(message.getMessageId(), message.getBody() == null ? "" : message.getBody());
      } catch (RuntimeException e) {
        // The exception's class and message only: they never hold an address or a position.
        errorLog.accept(
            "geolocation "
                + message.getMessageId()
                + " failed: "
                + e.getClass().getSimpleName()
                + ": "
                + e.getMessage());
        failures.add(new SQSBatchResponse.BatchItemFailure(message.getMessageId()));
      }
    }
    return new SQSBatchResponse(failures);
  }

  static NetworkLocator fromEnvironment(Map<String, String> env) {
    String devices = required(env, "DEVICES_TABLE");
    String locations = required(env, "LOCATION_TABLE");
    String url = env.get("GEOLOCATE_URL");
    URI endpoint = url == null || url.isBlank() ? BeaconDb.ENDPOINT : URI.create(url);
    DynamoDbClient db =
        DynamoDbClient.builder().httpClient(UrlConnectionHttpClient.create()).build();
    return new NetworkLocator(
        new DeviceLookup(db, devices, Clock.systemUTC(), REMEMBER_DEVICES),
        db,
        locations,
        BeaconDb.over(endpoint),
        Clock.systemUTC(),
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
