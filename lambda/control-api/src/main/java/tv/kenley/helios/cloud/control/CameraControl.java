package tv.kenley.helios.cloud.control;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;
import software.amazon.smithy.java.core.serde.document.Document;
import tv.kenley.helios.cloud.control.model.CameraCommandOutput;
import tv.kenley.helios.cloud.control.model.CameraNotFound;
import tv.kenley.helios.cloud.control.model.CameraRefusalReason;
import tv.kenley.helios.cloud.control.model.CameraRefused;
import tv.kenley.helios.cloud.control.model.CameraSummary;
import tv.kenley.helios.cloud.control.model.DeleteCameraOutput;
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.DeviceStateUnavailable;
import tv.kenley.helios.cloud.control.model.DeviceSummary;
import tv.kenley.helios.cloud.control.model.ListCamerasOutput;
import tv.kenley.helios.cloud.control.model.PutCameraInput;
import tv.kenley.helios.cloud.control.model.PutCameraOutput;

/**
 * The Control API's camera operations (helios-contract {@code control.smithy}, the {@code Camera}
 * resource): the cameras from the device's {@code ptz} shadow, and every change and move as an AWS
 * IoT command execution, answered by Helios's {@code ptz} module. The device sends VISCA over IP to
 * the camera on its LAN and checks the address is a local one; the cloud never contacts a camera.
 */
final class CameraControl {
  static final String PTZ_SHADOW = "ptz";
  static final String SET_COMMAND = "helios-ptz-camera-set-v1";
  static final String REMOVE_COMMAND = "helios-ptz-camera-remove-v1";
  static final String RECALL_COMMAND = "helios-ptz-preset-recall-v1";
  static final String SAVE_COMMAND = "helios-ptz-preset-save-v1";
  static final String HOME_COMMAND = "helios-ptz-home-v1";

  // CameraId, CameraName and CameraAddress (helios-contract control.smithy), for what the device
  // reports: entries that don't fit are left out of ListCameras.
  private static final Pattern CAMERA_ID = Pattern.compile("^[a-z0-9][a-z0-9-]{0,31}$");
  private static final Pattern CAMERA_NAME =
      Pattern.compile("^[^\\x00-\\x1F\\x7F\\s]([^\\x00-\\x1F\\x7F]*[^\\x00-\\x1F\\x7F\\s])?$");
  private static final Pattern CAMERA_ADDRESS = Pattern.compile("^[0-9A-Fa-f.:]{2,39}$");

  private final DeviceDirectory devices;
  private final Shadows shadows;
  private final CommandRunner runner;

  CameraControl(DeviceDirectory devices, Shadows shadows, CommandRunner runner) {
    this.devices = devices;
    this.shadows = shadows;
    this.runner = runner;
  }

  ListCamerasOutput list(String deviceId) {
    DeviceSummary device = device(deviceId);
    Document reported =
        shadows
            .get(device.getThingName(), PTZ_SHADOW)
            .map(ShadowJson::parse)
            .flatMap(document -> ShadowJson.at(document, "state", "reported"))
            .filter(r -> ShadowJson.isMap(r) && ShadowJson.has(r, "cameras"))
            .orElseThrow(() ->
                DeviceStateUnavailable.builder()
                    .message(
                        "The device doesn't report cameras (no ptz module, or its Helios predates"
                            + " camera control).")
                    .build());
    // In camera ID order.
    List<CameraSummary> cameras = new ArrayList<>();
    new TreeMap<>(ShadowJson.map(reported, "cameras"))
        .forEach((id, camera) -> camera(id, camera).ifPresent(cameras::add));
    ListCamerasOutput.Builder output = ListCamerasOutput.builder().cameras(cameras);
    ControlService.connection(device, output::connected, output::connectionChangedAt);
    return output.build();
  }

  PutCameraOutput put(PutCameraInput input) {
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("camera_id", input.getCameraId());
    if (input.getName() != null) {
      args.put("name", input.getName());
    }
    args.put("address", input.getAddress());
    args.put("port", input.getPort());
    Document result = run(input.getDeviceId(), SET_COMMAND, args);
    accepted(result, input.getCameraId());
    CameraSummary.Builder camera =
        CameraSummary.builder()
            .cameraId(input.getCameraId())
            .address(input.getAddress())
            .port(input.getPort());
    if (input.getName() != null) {
      camera.name(input.getName());
    }
    return PutCameraOutput.builder().camera(camera.build()).build();
  }

  DeleteCameraOutput delete(String deviceId, String cameraId) {
    Document result = run(deviceId, REMOVE_COMMAND, Map.of("camera_id", cameraId));
    return DeleteCameraOutput.builder()
        .removed(ShadowJson.bool(result, "removed").orElse(false))
        .build();
  }

  CameraCommandOutput recall(String deviceId, String cameraId, int preset) {
    return move(deviceId, cameraId, RECALL_COMMAND, preset);
  }

  CameraCommandOutput save(String deviceId, String cameraId, int preset) {
    return move(deviceId, cameraId, SAVE_COMMAND, preset);
  }

  CameraCommandOutput home(String deviceId, String cameraId) {
    return move(deviceId, cameraId, HOME_COMMAND, null);
  }

  /** A command sent to the camera itself; the answer has when it acknowledged or finished it. */
  private CameraCommandOutput move(
      String deviceId, String cameraId, String command, Integer preset) {
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("camera_id", cameraId);
    if (preset != null) {
      args.put("preset", preset);
    }
    Document result = run(deviceId, command, args);
    accepted(result, cameraId);
    Instant at;
    try {
      at =
          Instant.parse(
              ShadowJson.string(result, "at")
                  .orElseThrow(() -> new IllegalStateException("the device's answer has no time")));
    } catch (DateTimeParseException e) {
      throw new IllegalStateException("the device's answer has a bad time", e);
    }
    return CameraCommandOutput.builder().at(at).build();
  }

  /**
   * Runs {@code commandId} on the device and returns its result.
   *
   * @throws DeviceNotFound if there's no such device
   * @throws tv.kenley.helios.cloud.control.model.DeviceUnreachable if it doesn't answer in time
   * @throws CameraRefused if its Helios has no camera control
   */
  private Document run(String deviceId, String commandId, Map<String, Object> args) {
    Commands.Execution execution = runner.run(device(deviceId).getThingName(), commandId, args);
    if ("SUCCEEDED".equals(execution.status())) {
      return CommandRunner.result(execution);
    }
    String code = execution.reasonCode() == null ? "INTERNAL" : execution.reasonCode();
    String description = execution.reasonDescription() == null ? "" : execution.reasonDescription();
    if ("UNKNOWN_COMMAND".equals(code) || "MODULE_UNAVAILABLE".equals(code)) {
      throw refused(
          CameraRefusalReason.UNSUPPORTED,
          "The device has no camera control (its Helios predates it, or its ptz module isn't"
              + " running): "
              + description
              + ". Nothing was changed.");
    }
    throw new IllegalStateException("the device failed the command: " + code + " " + description);
  }

  /** Throws the device's refusal, if it refused. */
  private static void accepted(Document result, String cameraId) {
    if (ShadowJson.bool(result, "accepted").orElse(false)) {
      return;
    }
    String reason = ShadowJson.string(result, "reason").orElse("");
    if ("unknown_camera".equals(reason)) {
      throw CameraNotFound.builder().message("The device has no camera " + cameraId + ".").build();
    }
    throw switch (reason) {
      case "too_many" ->
          refused(
              CameraRefusalReason.TOO_MANY,
              "The device already has the most cameras it keeps (16). Nothing changed.");
      case "invalid_address" ->
          refused(
              CameraRefusalReason.INVALID_ADDRESS,
              "The address isn't an IP address. Nothing changed.");
      case "not_local" ->
          refused(
              CameraRefusalReason.NOT_LOCAL,
              "The address isn't on a local network, so the device won't send to it. Nothing"
                  + " changed.");
      case "no_answer" ->
          refused(
              CameraRefusalReason.NO_ANSWER,
              "The camera didn't answer on the device's LAN: check it's on, and its address and"
                  + " port.");
      case "camera_error" ->
          refused(
              CameraRefusalReason.CAMERA_ERROR,
              "The camera refused the command (for example, a preset it doesn't have).");
      default -> new IllegalStateException("the device refused with no known reason: " + reason);
    };
  }

  /** A camera as the device reports it, or empty if it doesn't fit CameraSummary. */
  private static Optional<CameraSummary> camera(String id, Document camera) {
    if (!CAMERA_ID.matcher(id).matches() || !ShadowJson.isMap(camera)) {
      return Optional.empty();
    }
    Optional<String> address =
        ShadowJson.string(camera, "address").filter(a -> CAMERA_ADDRESS.matcher(a).matches());
    Optional<Integer> port = ShadowJson.integer(camera, "port").filter(p -> p >= 1 && p <= 65535);
    if (address.isEmpty() || port.isEmpty()) {
      return Optional.empty();
    }
    CameraSummary.Builder builder =
        CameraSummary.builder().cameraId(id).address(address.get()).port(port.get());
    ShadowJson.string(camera, "name")
        .filter(n -> n.length() <= 64 && CAMERA_NAME.matcher(n).matches())
        .ifPresent(builder::name);
    return Optional.of(builder.build());
  }

  private DeviceSummary device(String deviceId) {
    return devices
        .get(deviceId)
        .orElseThrow(() -> DeviceNotFound.builder().message("No device " + deviceId + ".").build());
  }

  private static CameraRefused refused(CameraRefusalReason reason, String message) {
    return CameraRefused.builder().reason(reason).message(message).build();
  }
}
