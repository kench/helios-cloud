package tv.kenley.helios.cloud.control;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import software.amazon.smithy.java.core.serde.document.Document;
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.DeviceStateUnavailable;
import tv.kenley.helios.cloud.control.model.DeviceSummary;
import tv.kenley.helios.cloud.control.model.GetUplinkShapingOutput;
import tv.kenley.helios.cloud.control.model.PutUplinkShapingOutput;
import tv.kenley.helios.cloud.control.model.ResetUplinkShapingOutput;
import tv.kenley.helios.cloud.control.model.ShapingClassStats;
import tv.kenley.helios.cloud.control.model.ShapingQueue;
import tv.kenley.helios.cloud.control.model.ShapingRefusalReason;
import tv.kenley.helios.cloud.control.model.ShapingRefused;
import tv.kenley.helios.cloud.control.model.ShapingRule;
import tv.kenley.helios.cloud.control.model.ShapingSource;
import tv.kenley.helios.cloud.control.model.UplinkShaping;
import tv.kenley.helios.cloud.control.model.UplinkShapingState;

/**
 * The Control API's uplink shaping (LLD 3, section 11.10): the rules from the device's {@code net}
 * shadow, and changes as the {@code helios-net-shaping-set-v1} command, answered by Helios's net
 * module. The device saves the rules and {@code helios-routes} applies them; the cloud keeps
 * nothing.
 */
final class ShapingControl {
  static final String SET_COMMAND = "helios-net-shaping-set-v1";

  // ShapingMatch and ShapingRateKbps (helios-contract control.smithy), for what the device
  // reports: rules that don't fit are left out.
  private static final Pattern MATCH =
      Pattern.compile("^([A-Za-z0-9_.-]{1,15}|[A-Za-z0-9_.-]{0,14}\\*)$");
  private static final long MIN_RATE = 100;
  private static final long MAX_RATE = 1_000_000;

  private final DeviceDirectory devices;
  private final Shadows shadows;
  private final CommandRunner runner;

  ShapingControl(DeviceDirectory devices, Shadows shadows, CommandRunner runner) {
    this.devices = devices;
    this.shadows = shadows;
    this.runner = runner;
  }

  GetUplinkShapingOutput get(String deviceId) {
    DeviceSummary device = device(deviceId);
    Optional<Document> net =
        shadows.get(device.getThingName(), WifiControl.NET_SHADOW).map(ShadowJson::parse);
    Document shaping =
        net.flatMap(document -> ShadowJson.at(document, "state", "reported", "shaping"))
            .filter(ShadowJson::isMap)
            .orElseThrow(() ->
                DeviceStateUnavailable.builder()
                    .message(
                        "The device doesn't report uplink shaping (no net module, or its Helios"
                            + " predates shaping).")
                    .build());
    GetUplinkShapingOutput.Builder output =
        GetUplinkShapingOutput.builder().rules(rules(shaping)).source(source(shaping));
    net.flatMap(document ->
            ShadowJson.whole(document, "metadata", "reported", "shaping", "source", "timestamp"))
        .map(Instant::ofEpochSecond)
        .ifPresent(output::reportedAt);
    ControlService.connection(device, output::connected, output::connectionChangedAt);
    return output.build();
  }

  PutUplinkShapingOutput put(String deviceId, List<ShapingRule> rules) {
    List<Map<String, Object>> set = new ArrayList<>();
    for (ShapingRule rule : rules) {
      Map<String, Object> arg = new LinkedHashMap<>();
      arg.put("match", rule.getMatch());
      arg.put("rate_kbps", rule.getRateKbps());
      set.add(arg);
    }
    Document result = run(deviceId, Map.of("rules", Map.of("set", set)));
    return PutUplinkShapingOutput.builder().rules(rules(result)).source(source(result)).build();
  }

  ResetUplinkShapingOutput reset(String deviceId) {
    Document result = run(deviceId, Map.of("rules", Map.of("configured", Map.of())));
    return ResetUplinkShapingOutput.builder().rules(rules(result)).source(source(result)).build();
  }

  /**
   * Runs the command on the device and returns its result.
   *
   * @throws DeviceNotFound if there's no such device
   * @throws tv.kenley.helios.cloud.control.model.DeviceUnreachable if it doesn't answer in time
   * @throws ShapingRefused if its Helios has no uplink shaping
   */
  private Document run(String deviceId, Map<String, Object> args) {
    Commands.Execution execution = runner.run(device(deviceId).getThingName(), SET_COMMAND, args);
    if ("SUCCEEDED".equals(execution.status())) {
      return CommandRunner.result(execution);
    }
    String code = execution.reasonCode() == null ? "INTERNAL" : execution.reasonCode();
    String description = execution.reasonDescription() == null ? "" : execution.reasonDescription();
    if ("UNKNOWN_COMMAND".equals(code) || "MODULE_UNAVAILABLE".equals(code)) {
      throw ShapingRefused.builder()
          .reason(ShapingRefusalReason.UNSUPPORTED)
          .message(
              "The device can't take uplink shaping rules (its Helios predates them, its net"
                  + " module isn't running, or its network is read-only): "
                  + description
                  + ". Nothing was changed.")
          .build();
    }
    throw new IllegalStateException("the device failed the command: " + code + " " + description);
  }

  /** The rules in a report or an answer that fit the contract, in order. */
  static List<ShapingRule> rules(Document document) {
    List<ShapingRule> rules = new ArrayList<>();
    for (Document rule : ShadowJson.list(document, "rules")) {
      Optional<String> match =
          ShadowJson.string(rule, "match").filter(m -> MATCH.matcher(m).matches());
      Optional<Long> rate = ShadowJson.whole(rule, "rate_kbps").filter(ShapingControl::rateFits);
      if (match.isPresent() && rate.isPresent()) {
        rules.add(ShapingRule.builder().match(match.get()).rateKbps(rate.get().intValue()).build());
      }
    }
    return rules;
  }

  private static ShapingSource source(Document document) {
    return "control".equals(ShadowJson.string(document, "source").orElse(""))
        ? ShapingSource.CONTROL
        : ShapingSource.CONFIG;
  }

  private static boolean rateFits(long rate) {
    return rate >= MIN_RATE && rate <= MAX_RATE;
  }

  /** An uplink's {@code shaping} as GetDeviceUplinks shows it, if its rate and state fit. */
  static Optional<UplinkShaping> uplink(Document shaping) {
    if (!ShadowJson.isMap(shaping)) {
      return Optional.empty();
    }
    Optional<Long> rate = ShadowJson.whole(shaping, "rate_kbps").filter(ShapingControl::rateFits);
    Optional<UplinkShapingState> state =
        ShadowJson.string(shaping, "state")
            .map(s ->
                switch (s) {
                  case "applied" -> UplinkShapingState.APPLIED;
                  case "foreign_qdisc" -> UplinkShapingState.FOREIGN_QDISC;
                  case "failed" -> UplinkShapingState.FAILED;
                  default -> null;
                });
    if (rate.isEmpty() || state.isEmpty()) {
      return Optional.empty();
    }
    UplinkShaping.Builder out =
        UplinkShaping.builder().rateKbps(rate.get().intValue()).state(state.get());
    ShadowJson.string(shaping, "queue")
        .map(q ->
            switch (q) {
              case "cake" -> ShapingQueue.CAKE;
              case "htb" -> ShapingQueue.HTB;
              default -> null;
            })
        .ifPresent(out::queue);
    ShadowJson.at(shaping, "control").flatMap(ShapingControl::stats).ifPresent(out::control);
    ShadowJson.at(shaping, "stream").flatMap(ShapingControl::stats).ifPresent(out::stream);
    ShadowJson.string(shaping, "error").ifPresent(out::error);
    return Optional.of(out.build());
  }

  private static Optional<ShapingClassStats> stats(Document stats) {
    Optional<Long> sent = ShadowJson.whole(stats, "sent_bytes").filter(n -> n >= 0);
    Optional<Long> backlog = ShadowJson.whole(stats, "backlog_bytes").filter(n -> n >= 0);
    Optional<Long> drops = ShadowJson.whole(stats, "drops").filter(n -> n >= 0);
    if (sent.isEmpty() || backlog.isEmpty() || drops.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        ShapingClassStats.builder()
            .sentBytes(sent.get())
            .backlogBytes(backlog.get())
            .drops(drops.get())
            .build());
  }

  private DeviceSummary device(String deviceId) {
    return devices
        .get(deviceId)
        .orElseThrow(() -> DeviceNotFound.builder().message("No device " + deviceId + ".").build());
  }
}
