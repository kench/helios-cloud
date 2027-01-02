package tv.kenley.helios.cloud.control;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import java.net.URI;
import java.time.Clock;
import java.util.Map;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.iot.IotClient;
import software.amazon.awssdk.services.iotdataplane.IotDataPlaneClient;
import software.amazon.awssdk.services.iotjobsdataplane.IotJobsDataPlaneClient;
import tv.kenley.helios.cloud.common.LambdaEvents;

/**
 * The Lambda entry point for the Control API, behind IAM-authorized REST API routes and the
 * token-authorized HTTP API for browsers (payload format 1.0, the same event). Its handler string
 * is {@code tv.kenley.helios.cloud.control.ControlApiHandler::handleRequest}. It reads {@code
 * DEVICES_TABLE}, {@code METRICS_TABLE} (stream metrics, LLD 15), {@code LOCATION_TABLE} (location
 * history, LLD 17), {@code IOT_DATA_ENDPOINT} (the account's {@code iot:Data-ATS} host, for shadows
 * and for starting command executions) and {@code IOT_ARN_PREFIX} ({@code
 * arn:aws:iot:<region>:<account>}, for command and thing ARNs) from the environment, and team
 * access from {@code TEAM_ACCESS_MODE} and {@code ADMIN_TEAM_ID} (see {@link #teamAccess}). An
 * {@code ADMIN_TEAM_ID} that isn't a team ID is logged and ignored.
 */
public final class ControlApiHandler
    implements RequestHandler<APIGatewayProxyRequestEvent, APIGatewayProxyResponseEvent> {
  private final ControlApi api;

  /** The handler Lambda creates once per execution environment, configured from the environment. */
  public ControlApiHandler() {
    this(fromEnvironment(System.getenv()));
  }

  ControlApiHandler(ControlApi api) {
    this.api = api;
  }

  @Override
  public APIGatewayProxyResponseEvent handleRequest(
      APIGatewayProxyRequestEvent event, Context context) {
    Map<String, String> query =
        event.getQueryStringParameters() == null ? Map.of() : event.getQueryStringParameters();
    return LambdaEvents.response(api.handle(LambdaEvents.request(event, context), query));
  }

  /** The IoT data endpoint in {@code env}, as a URI. */
  static URI iotEndpoint(Map<String, String> env) {
    return URI.create("https://" + required(env, "IOT_DATA_ENDPOINT"));
  }

  private static ControlApi fromEnvironment(Map<String, String> env) {
    DynamoDbClient db =
        DynamoDbClient.builder().httpClient(UrlConnectionHttpClient.create()).build();
    IotDataPlaneClient iot =
        IotDataPlaneClient.builder()
            .httpClient(UrlConnectionHttpClient.create())
            .endpointOverride(iotEndpoint(env))
            .build();
    IotJobsDataPlaneClient jobs =
        IotJobsDataPlaneClient.builder()
            .httpClient(UrlConnectionHttpClient.create())
            .endpointOverride(iotEndpoint(env))
            .build();
    IotClient control = IotClient.builder().httpClient(UrlConnectionHttpClient.create()).build();
    DeviceDirectory devices =
        new DeviceDirectory(db, required(env, "DEVICES_TABLE"), Clock.systemUTC());
    IotShadows shadows = new IotShadows(iot);
    SettingsStore settings = new DynamoSettings(db, required(env, "SETTINGS_TABLE"));
    CommandRunner runner =
        new CommandRunner(
            new IotCommands(jobs, control, required(env, "IOT_ARN_PREFIX")),
            Clock.systemUTC(),
            duration -> Thread.sleep(duration));
    return new ControlApi(
        new ControlService(devices, shadows, new StreamCommands(runner, settings)),
        new WifiControl(devices, shadows, runner, settings),
        new HotspotControl(devices, shadows, runner),
        new PowerControl(devices, runner),
        new CameraControl(devices, shadows, runner),
        new ShapingControl(devices, shadows, runner),
        new StreamMetricsReader(devices, db, required(env, "METRICS_TABLE"), Clock.systemUTC()),
        new LocationHistoryReader(devices, db, required(env, "LOCATION_TABLE"), Clock.systemUTC()),
        devices,
        teamAccess(env),
        System.out::println,
        System.err::println,
        Clock.systemUTC());
  }

  /**
   * Team access from {@code TEAM_ACCESS_MODE} ({@code off}, {@code log} or {@code on}; {@code off}
   * when unset) and {@code ADMIN_TEAM_ID} (the admin team's ID; none when unset).
   */
  static TeamAccess teamAccess(Map<String, String> env) {
    String mode = env.get("TEAM_ACCESS_MODE");
    String admin = env.get("ADMIN_TEAM_ID");
    if (admin != null && !admin.isBlank() && !TeamAccess.isTeamId(admin)) {
      // Not fatal: IAM callers, and token callers with device assignments, still work.
      System.err.println("ADMIN_TEAM_ID isn't a team ID; there's no admin team");
      admin = null;
    }
    return new TeamAccess(
        mode == null || mode.isBlank() ? TeamAccess.Mode.OFF : TeamAccess.Mode.parse(mode),
        admin == null || admin.isBlank() ? null : admin);
  }

  static String required(Map<String, String> env, String name) {
    String value = env.get(name);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must be set");
    }
    return value;
  }
}
