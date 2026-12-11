package tv.kenley.helios.cloud.control;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import java.time.Instant;
import java.util.Map;
import java.util.function.Consumer;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/**
 * The Lambda entry point for AWS IoT's lifecycle events, from the topic rule on {@code
 * $aws/events/presence/+/+}: it records whether each device is connected (see {@link
 * DevicePresence}). Its handler string is {@code
 * tv.kenley.helios.cloud.control.PresenceHandler::handleRequest}, in the control API's package; it
 * reads {@code DEVICES_TABLE} from the environment.
 *
 * <p>The rule passes {@code clientId} (a device's thing name), {@code eventType} ({@code connected}
 * or {@code disconnected}), {@code timestamp} (epoch milliseconds) and, for a disconnect, {@code
 * disconnectReason}.
 */
public final class PresenceHandler implements RequestHandler<Map<String, Object>, Void> {
  /**
   * The reason AWS IoT gives when a client connects again with the same client ID: the old session
   * ends after the new one starts, so its disconnect doesn't mean the device went away.
   */
  static final String DUPLICATE_CLIENT_ID = "DUPLICATE_CLIENTID";

  private final DevicePresence presence;
  private final Consumer<String> log;

  /** The handler Lambda creates once per execution environment, configured from the environment. */
  public PresenceHandler() {
    this(fromEnvironment(System.getenv()), System.out::println);
  }

  PresenceHandler(DevicePresence presence, Consumer<String> log) {
    this.presence = presence;
    this.log = log;
  }

  /** Reads the environment before making a client, so a missing setting is what fails first. */
  private static DevicePresence fromEnvironment(Map<String, String> env) {
    String table = ControlApiHandler.required(env, "DEVICES_TABLE");
    return new DevicePresence(
        DynamoDbClient.builder().httpClient(UrlConnectionHttpClient.create()).build(), table);
  }

  @Override
  public Void handleRequest(Map<String, Object> event, Context context) {
    String clientId = event.get("clientId") instanceof String s ? s : null;
    String type = event.get("eventType") instanceof String s ? s : null;
    Long timestamp = event.get("timestamp") instanceof Number n ? n.longValue() : null;
    if (clientId == null
        || timestamp == null
        || !("connected".equals(type) || "disconnected".equals(type))) {
      log.accept("presence ignored: not a lifecycle event");
      return null;
    }
    boolean connected = "connected".equals(type);
    if (!connected && DUPLICATE_CLIENT_ID.equals(event.get("disconnectReason"))) {
      log.accept("presence ignored: " + clientId + " connected again");
      return null;
    }
    boolean changed = presence.record(clientId, connected, Instant.ofEpochMilli(timestamp));
    log.accept(
        "presence "
            + clientId
            + " "
            + type
            + (changed ? "" : " ignored: not a device, or older than the one recorded"));
    return null;
  }
}
