package tv.kenley.helios.cloud.control;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import software.amazon.smithy.java.core.serde.document.Document;
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.DevicePowerAction;
import tv.kenley.helios.cloud.control.model.DevicePowerInput;
import tv.kenley.helios.cloud.control.model.DevicePowerOutput;
import tv.kenley.helios.cloud.control.model.DevicePowerRefused;

/**
 * RebootDevice and PowerOffDevice (helios-contract {@code control.smithy}): Helios's {@code
 * power.reboot} and {@code power.poweroff} as AWS IoT command executions. The device answers at
 * once and goes down a few seconds later, so the response says when. Without {@code force}, it
 * refuses while a stream is live and changes nothing. Never retried: a device that didn't answer in
 * time may still be going down.
 */
final class PowerControl {
  static final String REBOOT_COMMAND = "helios-power-reboot-v1";
  static final String POWEROFF_COMMAND = "helios-power-poweroff-v1";

  private final DeviceDirectory devices;
  private final CommandRunner runner;

  PowerControl(DeviceDirectory devices, CommandRunner runner) {
    this.devices = devices;
    this.runner = runner;
  }

  DevicePowerOutput reboot(DevicePowerInput input) {
    return run(input, REBOOT_COMMAND);
  }

  DevicePowerOutput powerOff(DevicePowerInput input) {
    return run(input, POWEROFF_COMMAND);
  }

  /** The command's arguments: {@code force}, always sent. */
  static Map<String, Object> args(DevicePowerInput input) {
    return Map.of("force", Boolean.TRUE.equals(input.isForce()));
  }

  /**
   * Runs {@code commandId} and returns the device's answer.
   *
   * @throws DeviceNotFound if there's no such device
   * @throws tv.kenley.helios.cloud.control.model.DeviceUnreachable if it doesn't answer in time
   * @throws DevicePowerRefused if streams are live or its Helios has no power commands
   */
  private DevicePowerOutput run(DevicePowerInput input, String commandId) {
    String thing =
        devices
            .get(input.getDeviceId())
            .orElseThrow(() ->
                DeviceNotFound.builder().message("No device " + input.getDeviceId() + ".").build())
            .getThingName();
    Commands.Execution execution = runner.run(thing, commandId, args(input));
    if (!"SUCCEEDED".equals(execution.status())) {
      throw failure(execution);
    }
    Document result = CommandRunner.result(execution);
    if (!ShadowJson.bool(result, "accepted").orElse(false)) {
      throw DevicePowerRefused.builder()
          .reason("streams_live")
          .liveStreams(ShadowJson.strings(result, "live_streams"))
          .message(
              "Streams are live on the device, so it changed nothing. Send force to go ahead: they"
                  + " stop when it goes down.")
          .build();
    }
    DevicePowerAction action =
        switch (ShadowJson.string(result, "action").orElse("")) {
          case "reboot" -> DevicePowerAction.REBOOT;
          case "poweroff" -> DevicePowerAction.POWEROFF;
          default ->
              throw new IllegalStateException("the device's answer names no action: " + result);
        };
    Instant at;
    try {
      at =
          Instant.parse(
              ShadowJson.string(result, "at")
                  .orElseThrow(() -> new IllegalStateException("the device's answer has no time")));
    } catch (DateTimeParseException e) {
      throw new IllegalStateException("the device's answer has a bad time", e);
    }
    return DevicePowerOutput.builder().action(action).at(at).build();
  }

  /** The error for a command the device couldn't process. */
  private static RuntimeException failure(Commands.Execution execution) {
    String code = execution.reasonCode() == null ? "INTERNAL" : execution.reasonCode();
    String description = execution.reasonDescription() == null ? "" : execution.reasonDescription();
    if ("UNKNOWN_COMMAND".equals(code)) {
      return DevicePowerRefused.builder()
          .reason("unsupported")
          .message(
              "The device's Helios has no power commands (it predates them): "
                  + description
                  + ". Nothing was changed.")
          .build();
    }
    return new IllegalStateException("the device failed the command: " + code + " " + description);
  }
}
