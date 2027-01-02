package tv.kenley.helios.cloud.control;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import software.amazon.smithy.java.core.error.ModeledException;
import tv.kenley.helios.cloud.common.Json;
import tv.kenley.helios.cloud.common.RestJson;
import tv.kenley.helios.cloud.control.model.AccessDenied;
import tv.kenley.helios.cloud.control.model.CameraPresetInput;
import tv.kenley.helios.cloud.control.model.DeleteCameraInput;
import tv.kenley.helios.cloud.control.model.DeleteDeviceNameInput;
import tv.kenley.helios.cloud.control.model.DeleteHotspotInput;
import tv.kenley.helios.cloud.control.model.DeleteWifiNetworkInput;
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.DevicePowerInput;
import tv.kenley.helios.cloud.control.model.GetDeviceInput;
import tv.kenley.helios.cloud.control.model.GetDeviceLocationInput;
import tv.kenley.helios.cloud.control.model.GetDeviceUplinksInput;
import tv.kenley.helios.cloud.control.model.GetStreamInput;
import tv.kenley.helios.cloud.control.model.GetStreamMetricsInput;
import tv.kenley.helios.cloud.control.model.GetStreamStatusInput;
import tv.kenley.helios.cloud.control.model.GetUplinkShapingInput;
import tv.kenley.helios.cloud.control.model.HomeCameraInput;
import tv.kenley.helios.cloud.control.model.ListCamerasInput;
import tv.kenley.helios.cloud.control.model.ListDeviceLocationsInput;
import tv.kenley.helios.cloud.control.model.ListDevicesInput;
import tv.kenley.helios.cloud.control.model.ListHotspotsInput;
import tv.kenley.helios.cloud.control.model.ListInputsInput;
import tv.kenley.helios.cloud.control.model.ListProfilesInput;
import tv.kenley.helios.cloud.control.model.ListStreamSessionsInput;
import tv.kenley.helios.cloud.control.model.ListStreamsInput;
import tv.kenley.helios.cloud.control.model.ListWifiNetworksInput;
import tv.kenley.helios.cloud.control.model.MetricsStep;
import tv.kenley.helios.cloud.control.model.PutCameraInput;
import tv.kenley.helios.cloud.control.model.PutUplinkShapingInput;
import tv.kenley.helios.cloud.control.model.ResetUplinkShapingInput;
import tv.kenley.helios.cloud.control.model.SetDeviceNameInput;
import tv.kenley.helios.cloud.control.model.SetHotspotInput;
import tv.kenley.helios.cloud.control.model.SetStreamDestinationInput;
import tv.kenley.helios.cloud.control.model.SetWifiNetworkInput;
import tv.kenley.helios.cloud.control.model.StartStreamInput;
import tv.kenley.helios.cloud.control.model.StopStreamInput;
import tv.kenley.helios.cloud.control.model.UpdateStreamInput;

/**
 * The Control API's HTTP side, in {@code restJson1} (HLD section 7.3). API Gateway checks the
 * caller before the request gets here: an IAM signature (the REST API), or an identity provider
 * access token with the route's scope (the HTTP API for browsers). Every call writes one audit line
 * with the caller (an IAM ARN, or {@code <idp_iss>#<idp_sub>} for a token), and a destination
 * change also records the new destination (its SRT passphrase as {@code ***}), a Wi-Fi change the
 * SSID (never the passphrase), a rename the new name, a reboot or power-off whether it was forced,
 * and a camera command the camera and preset.
 *
 * <p>A token's caller may use only the devices their teams may ({@link TeamAccess}): a device they
 * can't read is {@code DeviceNotFound}, one they can read but not change {@code AccessDenied}, and
 * {@code ListDevices} lists only the devices they can read. Reads ({@code GET}) need {@code read},
 * everything else {@code write}. Unless team access is off, a token call's audit line also has the
 * caller's teams and, for a device, the decision ({@code access}) and the teams that granted it.
 */
final class ControlApi {
  private static final String DEVICES = "^/v1/control/devices";
  private static final String DEVICE = DEVICES + "/([^/]+)";
  private static final String STREAM = DEVICE + "/streams/([^/]+)";
  private static final String CAMERA = DEVICE + "/cameras/([^/]+)";

  private static final Pattern LIST_DEVICES = Pattern.compile(DEVICES + "$");
  private static final Pattern GET_DEVICE = Pattern.compile(DEVICE + "$");
  private static final Pattern NAME = Pattern.compile(DEVICE + "/name$");
  private static final Pattern INPUTS = Pattern.compile(DEVICE + "/inputs$");
  private static final Pattern PROFILES = Pattern.compile(DEVICE + "/profiles$");
  private static final Pattern LOCATION = Pattern.compile(DEVICE + "/location$");
  private static final Pattern LOCATIONS = Pattern.compile(DEVICE + "/locations$");
  private static final Pattern UPLINKS = Pattern.compile(DEVICE + "/uplinks$");
  private static final Pattern SHAPING = Pattern.compile(DEVICE + "/shaping$");
  private static final Pattern REBOOT = Pattern.compile(DEVICE + "/reboot$");
  private static final Pattern POWER_OFF = Pattern.compile(DEVICE + "/power-off$");
  private static final Pattern WIFI = Pattern.compile(DEVICE + "/wifi/networks$");
  private static final Pattern HOTSPOTS = Pattern.compile(DEVICE + "/cellular/hotspots$");
  private static final Pattern STREAMS = Pattern.compile(DEVICE + "/streams$");
  private static final Pattern ONE_STREAM = Pattern.compile(STREAM + "$");
  private static final Pattern START = Pattern.compile(STREAM + "/start$");
  private static final Pattern STOP = Pattern.compile(STREAM + "/stop$");
  private static final Pattern DESTINATION = Pattern.compile(STREAM + "/destination$");
  private static final Pattern STATUS = Pattern.compile(STREAM + "/status$");
  private static final Pattern SESSIONS = Pattern.compile(STREAM + "/sessions$");
  private static final Pattern METRICS = Pattern.compile(STREAM + "/metrics$");
  private static final Pattern CAMERAS = Pattern.compile(DEVICE + "/cameras$");
  private static final Pattern ONE_CAMERA = Pattern.compile(CAMERA + "$");
  private static final Pattern HOME = Pattern.compile(CAMERA + "/home$");
  private static final Pattern RECALL = Pattern.compile(CAMERA + "/presets/([^/]+)/recall$");
  private static final Pattern SAVE = Pattern.compile(CAMERA + "/presets/([^/]+)/save$");

  private final ControlService service;
  private final WifiControl wifi;
  private final HotspotControl hotspots;
  private final PowerControl power;
  private final CameraControl cameras;
  private final ShapingControl shaping;
  private final StreamMetricsReader metrics;
  private final LocationHistoryReader locations;
  private final DeviceDirectory devices;
  private final TeamAccess teamAccess;
  private final Consumer<String> auditLog;
  private final Consumer<String> errorLog;
  private final Clock clock;

  ControlApi(
      ControlService service,
      WifiControl wifi,
      HotspotControl hotspots,
      PowerControl power,
      CameraControl cameras,
      ShapingControl shaping,
      StreamMetricsReader metrics,
      LocationHistoryReader locations,
      DeviceDirectory devices,
      TeamAccess teamAccess,
      Consumer<String> auditLog,
      Consumer<String> errorLog,
      Clock clock) {
    this.service = service;
    this.wifi = wifi;
    this.hotspots = hotspots;
    this.power = power;
    this.cameras = cameras;
    this.shaping = shaping;
    this.metrics = metrics;
    this.locations = locations;
    this.devices = devices;
    this.teamAccess = teamAccess;
    this.auditLog = auditLog;
    this.errorLog = errorLog;
    this.clock = clock;
  }

  /** Handles one request, with its query parameters. Never throws. */
  RestJson.Response handle(RestJson.Request request, Map<String, String> query) {
    Optional<Route> found = route(request.method(), request.path());
    if (found.isEmpty()) {
      return RestJson.unknownOperation();
    }
    Route route = found.get();
    String result;
    String destination = null;
    String ssid = null;
    String name = null;
    Boolean force = null;
    List<String> teams =
        request.scopes() == null || teamAccess.mode() == TeamAccess.Mode.OFF
            ? null
            : TeamAccess.teams(request.scopes());
    TeamAccess.Decision decision = null;
    RestJson.Response response;
    try {
      if (teams != null && route.deviceId() != null) {
        Check check = check(route, teams, request.method().equals("GET"));
        decision = check.decision();
        enforce(route, check);
      }
      byte[] body = request.body();
      String device = route.deviceId();
      String stream = route.streamId();
      String camera = route.cameraId();
      response =
          switch (route.operation()) {
            case "ListDevices" -> {
              ListDevicesInput input =
                  RestJson.decode(
                      new byte[0],
                      ListDevicesInput.builder(),
                      b -> {
                        b.nextToken(query.get("nextToken"));
                        b.maxResults(integer(query.get("maxResults")));
                      });
              yield RestJson.ok(
                  200,
                  service.listDevices(
                      input.getNextToken(),
                      input.getMaxResults(),
                      access -> teams == null || teamAccess.visible(teams, access)));
            }
            case "GetDevice" -> {
              GetDeviceInput input =
                  RestJson.decode(new byte[0], GetDeviceInput.builder(), b -> b.deviceId(device));
              yield RestJson.ok(200, service.getDevice(input.getDeviceId()));
            }
            case "SetDeviceName" -> {
              SetDeviceNameInput input =
                  RestJson.decode(body, SetDeviceNameInput.builder(), b -> b.deviceId(device));
              name = input.getName();
              yield RestJson.ok(200, service.setDeviceName(input.getDeviceId(), input.getName()));
            }
            case "DeleteDeviceName" -> {
              DeleteDeviceNameInput input =
                  RestJson.decode(
                      new byte[0], DeleteDeviceNameInput.builder(), b -> b.deviceId(device));
              yield RestJson.ok(200, service.deleteDeviceName(input.getDeviceId()));
            }
            case "ListInputs" -> {
              ListInputsInput input =
                  RestJson.decode(new byte[0], ListInputsInput.builder(), b -> b.deviceId(device));
              yield RestJson.ok(200, service.listInputs(input.getDeviceId()));
            }
            case "ListProfiles" -> {
              ListProfilesInput input =
                  RestJson.decode(
                      new byte[0], ListProfilesInput.builder(), b -> b.deviceId(device));
              yield RestJson.ok(200, service.listProfiles(input.getDeviceId()));
            }
            case "GetDeviceLocation" -> {
              GetDeviceLocationInput input =
                  RestJson.decode(
                      new byte[0], GetDeviceLocationInput.builder(), b -> b.deviceId(device));
              var location = service.getDeviceLocation(input.getDeviceId());
              if (locations != null) {
                var network = locations.networkLocation(input.getDeviceId());
                if (network.isPresent()) {
                  location = location.toBuilder().networkLocation(network.get()).build();
                }
              }
              yield RestJson.ok(200, location);
            }
            case "ListDeviceLocations" -> {
              ListDeviceLocationsInput input =
                  RestJson.decode(
                      new byte[0],
                      ListDeviceLocationsInput.builder(),
                      b ->
                          b.deviceId(device)
                              .startTime(time("startTime", query.get("startTime")))
                              .endTime(time("endTime", query.get("endTime")))
                              .nextToken(query.get("nextToken"))
                              .maxResults(integer(query.get("maxResults"))));
              yield RestJson.ok(200, locations.list(input));
            }
            case "GetDeviceUplinks" -> {
              GetDeviceUplinksInput input =
                  RestJson.decode(
                      new byte[0],
                      GetDeviceUplinksInput.builder(),
                      b ->
                          b.deviceId(device)
                              .includePublicAddresses(
                                  bool(
                                      "includePublicAddresses",
                                      query.get("includePublicAddresses"))));
              yield RestJson.ok(
                  200,
                  service.getDeviceUplinks(
                      input.getDeviceId(), Boolean.TRUE.equals(input.isIncludePublicAddresses())));
            }
            case "GetUplinkShaping" -> {
              GetUplinkShapingInput input =
                  RestJson.decode(
                      new byte[0], GetUplinkShapingInput.builder(), b -> b.deviceId(device));
              yield RestJson.ok(200, shaping.get(input.getDeviceId()));
            }
            case "PutUplinkShaping" -> {
              PutUplinkShapingInput input =
                  RestJson.decode(body, PutUplinkShapingInput.builder(), b -> b.deviceId(device));
              yield RestJson.ok(
                  200,
                  shaping.put(input.getDeviceId(), input.getRules(), input.getDelayThresholdMs()));
            }
            case "ResetUplinkShaping" -> {
              ResetUplinkShapingInput input =
                  RestJson.decode(
                      new byte[0], ResetUplinkShapingInput.builder(), b -> b.deviceId(device));
              yield RestJson.ok(200, shaping.reset(input.getDeviceId()));
            }
            case "RebootDevice" -> {
              DevicePowerInput input =
                  RestJson.decode(body, DevicePowerInput.builder(), b -> b.deviceId(device));
              force = Boolean.TRUE.equals(input.isForce());
              yield RestJson.ok(202, power.reboot(input));
            }
            case "PowerOffDevice" -> {
              DevicePowerInput input =
                  RestJson.decode(body, DevicePowerInput.builder(), b -> b.deviceId(device));
              force = Boolean.TRUE.equals(input.isForce());
              yield RestJson.ok(202, power.powerOff(input));
            }
            case "ListWifiNetworks" -> {
              ListWifiNetworksInput input =
                  RestJson.decode(
                      new byte[0], ListWifiNetworksInput.builder(), b -> b.deviceId(device));
              yield RestJson.ok(200, wifi.list(input.getDeviceId()));
            }
            case "SetWifiNetwork" -> {
              SetWifiNetworkInput input =
                  RestJson.decode(body, SetWifiNetworkInput.builder(), b -> b.deviceId(device));
              ssid = input.getSsid();
              yield RestJson.ok(200, wifi.set(input));
            }
            case "DeleteWifiNetwork" -> {
              DeleteWifiNetworkInput input =
                  RestJson.decode(
                      new byte[0],
                      DeleteWifiNetworkInput.builder(),
                      b -> b.deviceId(device).ssid(query.get("ssid")));
              ssid = input.getSsid();
              yield RestJson.ok(200, wifi.delete(input.getDeviceId(), input.getSsid()));
            }
            case "ListHotspots" -> {
              ListHotspotsInput input =
                  RestJson.decode(
                      new byte[0], ListHotspotsInput.builder(), b -> b.deviceId(device));
              yield RestJson.ok(200, hotspots.list(input.getDeviceId()));
            }
            case "SetHotspot" -> {
              SetHotspotInput input =
                  RestJson.decode(body, SetHotspotInput.builder(), b -> b.deviceId(device));
              name = input.getName();
              yield RestJson.ok(200, hotspots.set(input));
            }
            case "DeleteHotspot" -> {
              DeleteHotspotInput input =
                  RestJson.decode(
                      new byte[0],
                      DeleteHotspotInput.builder(),
                      b -> b.deviceId(device).name(query.get("name")));
              name = input.getName();
              yield RestJson.ok(200, hotspots.delete(input.getDeviceId(), input.getName()));
            }
            case "ListCameras" -> {
              ListCamerasInput input =
                  RestJson.decode(new byte[0], ListCamerasInput.builder(), b -> b.deviceId(device));
              yield RestJson.ok(200, cameras.list(input.getDeviceId()));
            }
            case "PutCamera" -> {
              PutCameraInput input =
                  RestJson.decode(
                      body, PutCameraInput.builder(), b -> b.deviceId(device).cameraId(camera));
              yield RestJson.ok(200, cameras.put(input));
            }
            case "DeleteCamera" -> {
              DeleteCameraInput input =
                  RestJson.decode(
                      new byte[0],
                      DeleteCameraInput.builder(),
                      b -> b.deviceId(device).cameraId(camera));
              yield RestJson.ok(200, cameras.delete(input.getDeviceId(), input.getCameraId()));
            }
            case "RecallCameraPreset", "SaveCameraPreset" -> {
              CameraPresetInput input =
                  RestJson.decode(
                      new byte[0],
                      CameraPresetInput.builder(),
                      b -> b.deviceId(device).cameraId(camera).preset(preset(route.preset())));
              yield RestJson.ok(
                  200,
                  route.operation().equals("RecallCameraPreset")
                      ? cameras.recall(input.getDeviceId(), input.getCameraId(), input.getPreset())
                      : cameras.save(input.getDeviceId(), input.getCameraId(), input.getPreset()));
            }
            case "HomeCamera" -> {
              HomeCameraInput input =
                  RestJson.decode(
                      new byte[0],
                      HomeCameraInput.builder(),
                      b -> b.deviceId(device).cameraId(camera));
              yield RestJson.ok(200, cameras.home(input.getDeviceId(), input.getCameraId()));
            }
            case "ListStreams" -> {
              ListStreamsInput input =
                  RestJson.decode(new byte[0], ListStreamsInput.builder(), b -> b.deviceId(device));
              yield RestJson.ok(200, service.listStreams(input.getDeviceId()));
            }
            case "GetStream" -> {
              GetStreamInput input =
                  RestJson.decode(
                      new byte[0],
                      GetStreamInput.builder(),
                      b -> b.deviceId(device).streamId(stream));
              yield RestJson.ok(200, service.getStream(input.getDeviceId(), input.getStreamId()));
            }
            case "GetStreamStatus" -> {
              GetStreamStatusInput input =
                  RestJson.decode(
                      new byte[0],
                      GetStreamStatusInput.builder(),
                      b -> b.deviceId(device).streamId(stream));
              yield RestJson.ok(
                  200, service.getStreamStatus(input.getDeviceId(), input.getStreamId()));
            }
            case "ListStreamSessions" -> {
              ListStreamSessionsInput input =
                  RestJson.decode(
                      new byte[0],
                      ListStreamSessionsInput.builder(),
                      b ->
                          b.deviceId(device)
                              .streamId(stream)
                              .nextToken(query.get("nextToken"))
                              .maxResults(integer(query.get("maxResults"))));
              yield RestJson.ok(200, metrics.list(input));
            }
            case "GetStreamMetrics" -> {
              GetStreamMetricsInput input =
                  RestJson.decode(
                      new byte[0],
                      GetStreamMetricsInput.builder(),
                      b ->
                          b.deviceId(device)
                              .streamId(stream)
                              .sessionId(query.get("sessionId"))
                              .windows(bool("windows", query.get("windows")))
                              .afterSeq(whole("afterSeq", query.get("afterSeq")))
                              .step(
                                  query.get("step") == null
                                      ? null
                                      : MetricsStep.from(query.get("step")))
                              .nextToken(query.get("nextToken"))
                              .maxResults(integer(query.get("maxResults"))));
              yield RestJson.ok(200, metrics.get(input));
            }
            case "StartStream" -> {
              StartStreamInput input =
                  RestJson.decode(
                      body, StartStreamInput.builder(), b -> b.deviceId(device).streamId(stream));
              yield RestJson.ok(202, service.start(input.getDeviceId(), input.getStreamId()));
            }
            case "StopStream" -> {
              StopStreamInput input =
                  RestJson.decode(
                      body, StopStreamInput.builder(), b -> b.deviceId(device).streamId(stream));
              yield RestJson.ok(202, service.stop(input.getDeviceId(), input.getStreamId()));
            }
            case "UpdateStream" -> {
              UpdateStreamInput input =
                  RestJson.decode(
                      body, UpdateStreamInput.builder(), b -> b.deviceId(device).streamId(stream));
              yield RestJson.ok(202, service.update(input));
            }
            default -> {
              SetStreamDestinationInput input =
                  RestJson.decode(
                      body,
                      SetStreamDestinationInput.builder(),
                      b -> b.deviceId(device).streamId(stream));
              destination = Destinations.redact(input.getUrl());
              yield RestJson.ok(202, service.setDestination(input));
            }
          };
      result = "ok";
    } catch (ModeledException e) {
      result = RestJson.errorType(e);
      response = RestJson.error(e);
    } catch (RuntimeException e) {
      errorLog.accept(route.operation() + " failed: " + e);
      result = "InternalError";
      response = RestJson.internalError();
    }
    auditLog.accept(audit(request, route, teams, decision, destination, ssid, name, force, result));
    return response;
  }

  /** A decision on a route's device, and whether the caller may at least read it. */
  private record Check(TeamAccess.Decision decision, boolean canRead) {}

  /**
   * The decision for a token's caller with {@code teams} on the route's device, for a read or a
   * change.
   */
  private Check check(Route route, List<String> teams, boolean read) {
    // A malformed ID has no record; it isn't looked up.
    Map<String, String> access =
        route.deviceId().matches("^d-[0-9A-HJKMNP-TV-Z]{26}$")
            ? devices.access(route.deviceId()).orElse(Map.of())
            : Map.of();
    TeamAccess.Decision canRead = teamAccess.decide(teams, access, TeamAccess.Level.READ);
    return new Check(
        read ? canRead : teamAccess.decide(teams, access, TeamAccess.Level.WRITE),
        canRead.allowed());
  }

  /**
   * Refuses the request if team access is enforced and {@code check} doesn't allow it.
   *
   * @throws DeviceNotFound if the caller can't read the device (or there's none)
   * @throws AccessDenied if the caller can read the device but not change it
   */
  private void enforce(Route route, Check check) {
    if (teamAccess.mode() != TeamAccess.Mode.ON || check.decision().allowed()) {
      return;
    }
    if (!check.canRead()) {
      throw DeviceNotFound.builder().message("No device " + route.deviceId() + ".").build();
    }
    throw AccessDenied.builder()
        .message("Your teams may read device " + route.deviceId() + " but not change it.")
        .build();
  }

  /** {@code text} as an int, or {@code null}; a non-number becomes a validation error. */
  private static Integer integer(String text) {
    if (text == null) {
      return null;
    }
    try {
      return Integer.valueOf(text);
    } catch (NumberFormatException e) {
      throw software.amazon.smithy.java.framework.model.ValidationException.builder()
          .message("maxResults must be a number.")
          .build();
    }
  }

  /** {@code text} as a long, or {@code null}; a non-number becomes a validation error. */
  private static Long whole(String name, String text) {
    if (text == null) {
      return null;
    }
    try {
      return Long.valueOf(text);
    } catch (NumberFormatException e) {
      throw software.amazon.smithy.java.framework.model.ValidationException.builder()
          .message(name + " must be a number.")
          .build();
    }
  }

  /**
   * {@code text} as an RFC 3339 date-time, or {@code null}; anything else is a validation error.
   */
  private static Instant time(String name, String text) {
    if (text == null) {
      return null;
    }
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException e) {
      throw software.amazon.smithy.java.framework.model.ValidationException.builder()
          .message(name + " must be an RFC 3339 date-time.")
          .build();
    }
  }

  /** A preset number from the path: digits only, so the range check sees what was sent. */
  private static Integer preset(String text) {
    if (text == null || !text.matches("[0-9]{1,3}")) {
      throw software.amazon.smithy.java.framework.model.ValidationException.builder()
          .message("preset must be a number from 0 to 255.")
          .build();
    }
    return Integer.valueOf(text);
  }

  private static Boolean bool(String name, String text) {
    if (text == null) {
      return null;
    }
    return switch (text) {
      case "true" -> true;
      case "false" -> false;
      default ->
          throw software.amazon.smithy.java.framework.model.ValidationException.builder()
              .message(name + " must be true or false.")
              .build();
    };
  }

  /**
   * A request's operation and path parameters: a stream's ID, or a camera's ID and preset number,
   * when the path has them.
   */
  record Route(
      String operation, String deviceId, String streamId, String cameraId, String preset) {}

  static Optional<Route> route(String method, String path) {
    record Rule(String method, Pattern pattern, String operation, boolean camera) {
      Rule(String method, Pattern pattern, String operation) {
        this(method, pattern, operation, false);
      }
    }

    List<Rule> rules =
        List.of(
            new Rule("GET", LIST_DEVICES, "ListDevices"),
            new Rule("GET", GET_DEVICE, "GetDevice"),
            new Rule("PUT", NAME, "SetDeviceName"),
            new Rule("DELETE", NAME, "DeleteDeviceName"),
            new Rule("GET", INPUTS, "ListInputs"),
            new Rule("GET", PROFILES, "ListProfiles"),
            new Rule("GET", LOCATION, "GetDeviceLocation"),
            new Rule("GET", LOCATIONS, "ListDeviceLocations"),
            new Rule("GET", UPLINKS, "GetDeviceUplinks"),
            new Rule("GET", SHAPING, "GetUplinkShaping"),
            new Rule("PUT", SHAPING, "PutUplinkShaping"),
            new Rule("DELETE", SHAPING, "ResetUplinkShaping"),
            new Rule("POST", REBOOT, "RebootDevice"),
            new Rule("POST", POWER_OFF, "PowerOffDevice"),
            new Rule("GET", WIFI, "ListWifiNetworks"),
            new Rule("PUT", WIFI, "SetWifiNetwork"),
            new Rule("DELETE", WIFI, "DeleteWifiNetwork"),
            new Rule("GET", HOTSPOTS, "ListHotspots"),
            new Rule("PUT", HOTSPOTS, "SetHotspot"),
            new Rule("DELETE", HOTSPOTS, "DeleteHotspot"),
            new Rule("GET", STREAMS, "ListStreams"),
            new Rule("GET", ONE_STREAM, "GetStream"),
            new Rule("PATCH", ONE_STREAM, "UpdateStream"),
            new Rule("GET", STATUS, "GetStreamStatus"),
            new Rule("GET", SESSIONS, "ListStreamSessions"),
            new Rule("GET", METRICS, "GetStreamMetrics"),
            new Rule("POST", START, "StartStream"),
            new Rule("POST", STOP, "StopStream"),
            new Rule("PUT", DESTINATION, "SetStreamDestination"),
            new Rule("GET", CAMERAS, "ListCameras"),
            new Rule("PUT", ONE_CAMERA, "PutCamera", true),
            new Rule("DELETE", ONE_CAMERA, "DeleteCamera", true),
            new Rule("POST", HOME, "HomeCamera", true),
            new Rule("POST", RECALL, "RecallCameraPreset", true),
            new Rule("POST", SAVE, "SaveCameraPreset", true));
    for (Rule rule : rules) {
      Matcher matcher = rule.pattern().matcher(path);
      if (rule.method().equals(method) && matcher.matches()) {
        String deviceId = matcher.groupCount() >= 1 ? matcher.group(1) : null;
        String second = matcher.groupCount() >= 2 ? matcher.group(2) : null;
        String third = matcher.groupCount() >= 3 ? matcher.group(3) : null;
        return Optional.of(
            rule.camera()
                ? new Route(rule.operation(), deviceId, null, second, third)
                : new Route(rule.operation(), deviceId, second, null, null));
      }
    }
    return Optional.empty();
  }

  private String audit(
      RestJson.Request request,
      Route route,
      List<String> teams,
      TeamAccess.Decision decision,
      String destination,
      String ssid,
      String name,
      Boolean force,
      String result) {
    List<String> fields = new ArrayList<>();
    fields.add(Json.field("type", "control-audit"));
    fields.add(Json.field("time", clock.instant().toString()));
    fields.add(Json.field("requestId", request.requestId()));
    fields.add(Json.field("operation", route.operation()));
    fields.add(Json.field("caller", request.caller() == null ? "unknown" : request.caller()));
    fields.add(Json.field("sourceIp", request.sourceIp()));
    if (route.deviceId() != null) {
      fields.add(Json.field("deviceId", route.deviceId()));
    }
    if (route.streamId() != null) {
      fields.add(Json.field("streamId", route.streamId()));
    }
    if (route.cameraId() != null) {
      fields.add(Json.field("cameraId", route.cameraId()));
    }
    if (route.preset() != null) {
      fields.add(Json.field("preset", route.preset()));
    }
    if (destination != null) {
      fields.add(Json.field("destination", destination));
    }
    if (ssid != null) {
      fields.add(Json.field("ssid", ssid));
    }
    if (name != null) {
      fields.add(Json.field("name", name));
    }
    if (force != null) {
      fields.add("\"force\":" + force);
    }
    if (teams != null) {
      fields.add("\"teams\":" + Json.array(teams));
      fields.add(Json.field("teamAccess", teamAccess.mode().name().toLowerCase(Locale.ROOT)));
    }
    if (decision != null) {
      fields.add(Json.field("access", decision.allowed() ? "allowed" : "denied"));
      fields.add("\"grantedBy\":" + Json.array(decision.grantedBy()));
    }
    fields.add(Json.field("result", result));
    return "{" + String.join(",", fields) + "}";
  }
}
