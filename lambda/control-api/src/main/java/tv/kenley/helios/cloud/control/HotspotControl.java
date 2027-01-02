package tv.kenley.helios.cloud.control;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import software.amazon.smithy.java.core.serde.document.Document;
import tv.kenley.helios.cloud.control.model.CellularSignal;
import tv.kenley.helios.cloud.control.model.DeleteHotspotOutput;
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.DeviceStateUnavailable;
import tv.kenley.helios.cloud.control.model.DeviceSummary;
import tv.kenley.helios.cloud.control.model.Hotspot;
import tv.kenley.helios.cloud.control.model.HotspotCredential;
import tv.kenley.helios.cloud.control.model.HotspotRefused;
import tv.kenley.helios.cloud.control.model.HotspotSecurity;
import tv.kenley.helios.cloud.control.model.HotspotVendor;
import tv.kenley.helios.cloud.control.model.ListHotspotsOutput;
import tv.kenley.helios.cloud.control.model.SetHotspotInput;
import tv.kenley.helios.cloud.control.model.SetHotspotOutput;

/**
 * The Control API's mobile-hotspot operations (LLD 3, section 9): the hotspots a device reads
 * cellular signal from, from its {@code net} shadow, and changes as AWS IoT command executions,
 * answered by the device. A hotspot's configuration is merged with its latest reading, with the
 * reported {@code snake_case} fields mapped to the API's {@code camelCase}, exactly as the device's
 * own Control API does (LLD 13). A management credential is sealed to the device's key from its
 * {@code helios} shadow, since AWS keeps a command's parameters; unlike a Wi-Fi passphrase it's
 * never kept here and never reported ({@code security} says only whether one is set).
 */
final class HotspotControl {
  static final String NET_SHADOW = "net";
  static final String SET_COMMAND = "helios-net-cellular-set-v1";
  static final String REMOVE_COMMAND = "helios-net-cellular-remove-v1";

  private final DeviceDirectory devices;
  private final Shadows shadows;
  private final CommandRunner runner;

  HotspotControl(
      DeviceDirectory devices,
      Shadows shadows,
      Commands commands,
      Clock clock,
      CommandRunner.Pause pause) {
    this(devices, shadows, new CommandRunner(commands, clock, pause));
  }

  HotspotControl(DeviceDirectory devices, Shadows shadows, CommandRunner runner) {
    this.devices = devices;
    this.shadows = shadows;
    this.runner = runner;
  }

  ListHotspotsOutput list(String deviceId) {
    DeviceSummary device = device(deviceId);
    Document net =
        shadows
            .get(device.getThingName(), NET_SHADOW)
            .map(ShadowJson::parse)
            .flatMap(document -> ShadowJson.at(document, "state", "reported"))
            .orElseThrow(() ->
                DeviceStateUnavailable.builder()
                    .message("The device doesn't report its network state (no net module).")
                    .build());
    if (!ShadowJson.has(net, "hotspots")) {
      throw DeviceStateUnavailable.builder()
          .message(
              "The device doesn't report mobile hotspots (no net module, or its Helios predates"
                  + " cellular).")
          .build();
    }
    List<Hotspot> hotspots = new ArrayList<>();
    for (Document hotspot : ShadowJson.list(net, "hotspots")) {
      hotspot(hotspot).ifPresent(hotspots::add);
    }
    ListHotspotsOutput.Builder output = ListHotspotsOutput.builder().hotspots(hotspots);
    ControlService.connection(device, output::connected, output::connectionChangedAt);
    return output.build();
  }

  SetHotspotOutput set(SetHotspotInput input) {
    final String thing = thing(input.getDeviceId());
    String name = input.getName();
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("name", name);
    args.put("vendor", input.getVendor().getValue());
    args.put("interface", input.getInterface());
    if (input.getHost() != null) {
      args.put("host", input.getHost());
    }
    if (input.getPort() != null) {
      args.put("port", input.getPort());
    }
    HotspotCredential credential = input.getCredential();
    if (credential != null) {
      String key =
          Sealing.deviceKey(shadows, thing)
              .orElseThrow(() ->
                  refused(
                      "no_secrets_key",
                      "The device doesn't report a key to seal the credential to (its Helios"
                          + " predates sealed secrets, or its token can't make one)."));
      Map<String, Object> arg = new LinkedHashMap<>();
      if (credential.getUsername() != null) {
        arg.put("username", credential.getUsername());
      }
      arg.putAll(
          Sealing.sealedArg(
              key,
              thing,
              "net.cellular.credential " + name,
              credential.getSecret().getBytes(StandardCharsets.UTF_8)));
      args.put("credential", arg);
    }
    Document result = run(thing, SET_COMMAND, args);
    Hotspot hotspot =
        ShadowJson.at(result, "hotspot")
            .flatMap(HotspotControl::hotspot)
            .orElseThrow(() -> new IllegalStateException("the device's answer has no hotspot"));
    return SetHotspotOutput.builder().hotspot(hotspot).build();
  }

  DeleteHotspotOutput delete(String deviceId, String name) {
    String thing = thing(deviceId);
    Document result = run(thing, REMOVE_COMMAND, Map.of("name", name));
    return DeleteHotspotOutput.builder()
        .removed(ShadowJson.bool(result, "removed").orElse(false))
        .build();
  }

  /**
   * Runs {@code commandId} on the device with {@code args} and returns its result.
   *
   * @throws tv.kenley.helios.cloud.control.model.DeviceUnreachable if it doesn't answer in time
   * @throws HotspotRefused if it refuses
   */
  private Document run(String thing, String commandId, Map<String, Object> args) {
    Commands.Execution execution = runner.run(thing, commandId, args);
    if ("SUCCEEDED".equals(execution.status())) {
      return CommandRunner.result(execution);
    }
    throw refusal(execution);
  }

  /** The device's error as a refusal, its code lower-cased as the reason. */
  private static RuntimeException refusal(Commands.Execution execution) {
    String code = execution.reasonCode() == null ? "INTERNAL" : execution.reasonCode();
    String reason =
        switch (code) {
          // A Helios without the net module's cellular commands.
          case "UNKNOWN_COMMAND" -> "unsupported";
          case "INTERNAL", "MODULE_UNAVAILABLE" -> "apply_failed";
          default -> code.toLowerCase(Locale.ROOT);
        };
    String message =
        execution.reasonDescription() == null
            ? "The device refused the change (" + code + ")."
            : execution.reasonDescription();
    return refused(reason, message);
  }

  /**
   * A hotspot as the device reports it: its configuration and latest reading, with the reported
   * {@code snake_case} fields mapped to the API's {@code camelCase}. Empty when a required field is
   * missing or has an unknown value, so a partial entry is dropped rather than returned.
   */
  private static Optional<Hotspot> hotspot(Document hotspot) {
    Optional<String> name = ShadowJson.string(hotspot, "name");
    Optional<String> vendor = ShadowJson.string(hotspot, "vendor");
    Optional<String> iface = ShadowJson.string(hotspot, "interface");
    Optional<String> security = ShadowJson.string(hotspot, "security");
    Optional<Integer> port = ShadowJson.integer(hotspot, "port");
    if (name.isEmpty()
        || vendor.isEmpty()
        || iface.isEmpty()
        || security.isEmpty()
        || port.isEmpty()) {
      return Optional.empty();
    }
    HotspotVendor kind = vendor(vendor.get());
    HotspotSecurity kept = security(security.get());
    if (kind == null || kept == null) {
      return Optional.empty();
    }
    Hotspot.Builder builder =
        Hotspot.builder()
            .name(name.get())
            .vendor(kind)
            .interfaceMember(iface.get())
            .port(port.get())
            .security(kept);
    ShadowJson.string(hotspot, "host").ifPresent(builder::host);
    ShadowJson.string(hotspot, "address").ifPresent(builder::address);
    ShadowJson.string(hotspot, "operator").ifPresent(builder::operator);
    ShadowJson.string(hotspot, "technology").ifPresent(builder::technology);
    ShadowJson.bool(hotspot, "roaming").ifPresent(builder::roaming);
    ShadowJson.string(hotspot, "cell_id").ifPresent(builder::cellId);
    ShadowJson.string(hotspot, "plmn").ifPresent(builder::plmn);
    List<String> bands = ShadowJson.strings(hotspot, "bands");
    if (!bands.isEmpty()) {
      builder.bands(bands);
    }
    signal(hotspot, "lte").ifPresent(builder::lte);
    signal(hotspot, "nr5g").ifPresent(builder::nr5g);
    ShadowJson.string(hotspot, "error").ifPresent(builder::error);
    return Optional.of(builder.build());
  }

  /** A signal block ({@code lte} or {@code nr5g}), its metrics mapped to {@code camelCase}. */
  private static Optional<CellularSignal> signal(Document hotspot, String key) {
    Optional<Document> node = ShadowJson.at(hotspot, key).filter(ShadowJson::isMap);
    if (node.isEmpty()) {
      return Optional.empty();
    }
    Document signal = node.get();
    CellularSignal.Builder builder = CellularSignal.builder();
    ShadowJson.integer(signal, "rsrp_dbm").ifPresent(builder::rsrpDbm);
    ShadowJson.integer(signal, "rsrq_db").ifPresent(builder::rsrqDb);
    ShadowJson.integer(signal, "sinr_db").ifPresent(builder::sinrDb);
    ShadowJson.integer(signal, "rssi_dbm").ifPresent(builder::rssiDbm);
    return Optional.of(builder.build());
  }

  private static HotspotVendor vendor(String value) {
    return switch (value) {
      case "netgear" -> HotspotVendor.NETGEAR;
      case "fujisoft" -> HotspotVendor.FUJISOFT;
      case "glinet" -> HotspotVendor.GLINET;
      default -> null;
    };
  }

  private static HotspotSecurity security(String value) {
    return switch (value) {
      case "none" -> HotspotSecurity.NONE;
      case "password" -> HotspotSecurity.PASSWORD;
      default -> null;
    };
  }

  private String thing(String deviceId) {
    return device(deviceId).getThingName();
  }

  private DeviceSummary device(String deviceId) {
    return devices
        .get(deviceId)
        .orElseThrow(() -> DeviceNotFound.builder().message("No device " + deviceId + ".").build());
  }

  private static HotspotRefused refused(String reason, String message) {
    return HotspotRefused.builder().reason(reason).message(message).build();
  }
}
