package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.DeviceRole;
import tv.kenley.helios.cloud.control.model.DeviceStateUnavailable;
import tv.kenley.helios.cloud.control.model.DeviceStatus;
import tv.kenley.helios.cloud.control.model.DeviceSummary;
import tv.kenley.helios.cloud.control.model.DeviceUnreachable;
import tv.kenley.helios.cloud.control.model.GetUplinkShapingOutput;
import tv.kenley.helios.cloud.control.model.PutUplinkShapingOutput;
import tv.kenley.helios.cloud.control.model.ResetUplinkShapingOutput;
import tv.kenley.helios.cloud.control.model.ShapingAutoPhase;
import tv.kenley.helios.cloud.control.model.ShapingAutoSignal;
import tv.kenley.helios.cloud.control.model.ShapingClassStats;
import tv.kenley.helios.cloud.control.model.ShapingQueue;
import tv.kenley.helios.cloud.control.model.ShapingRefusalReason;
import tv.kenley.helios.cloud.control.model.ShapingRefused;
import tv.kenley.helios.cloud.control.model.ShapingRule;
import tv.kenley.helios.cloud.control.model.ShapingSource;
import tv.kenley.helios.cloud.control.model.UplinkShaping;
import tv.kenley.helios.cloud.control.model.UplinkShapingAuto;
import tv.kenley.helios.cloud.control.model.UplinkShapingState;

class ShapingControlTest {
  static final String ID = DeviceDirectoryTest.ID;
  static final String THING = DeviceDirectoryTest.THING;

  private ControlServiceTest.FakeShadows shadows;
  private WifiControlTest.FakeCommands commands;
  private ShapingControl shaping;

  @BeforeEach
  void setUp() {
    shadows = new ControlServiceTest.FakeShadows();
    commands = new WifiControlTest.FakeCommands();
    WifiControlTest.Moving clock = new WifiControlTest.Moving();
    DeviceDirectory devices = mock(DeviceDirectory.class);
    when(devices.get(ID))
        .thenReturn(
            Optional.of(
                DeviceSummary.builder()
                    .deviceId(ID)
                    .thingName(THING)
                    .role(DeviceRole.TRANSCODER)
                    .status(DeviceStatus.ACTIVE)
                    .connected(true)
                    .connectionChangedAt(Instant.parse("2026-12-24T06:00:00Z"))
                    .build()));
    shaping =
        new ShapingControl(
            devices,
            shadows,
            new CommandRunner(commands, clock, duration -> clock.now = clock.now.plus(duration)));
  }

  private static ShapingRule rule(String match, int rate) {
    return ShapingRule.builder().match(match).rateKbps(rate).build();
  }

  private String rawArgs() {
    return new String(
        Base64.getDecoder().decode(commands.started.getLast().args()), StandardCharsets.UTF_8);
  }

  private void answers(String result) {
    commands.answer(new Commands.Execution("SUCCEEDED", null, null, result));
  }

  @Test
  void getsTheReportedRulesWithTheirSourceAndTime() {
    shadows.documents.put(
        THING + "/net",
        ("{\"state\":{\"reported\":{\"shaping\":{\"rules\":["
                + "{\"match\":\"enx*\",\"rate_kbps\":5000},"
                + "{\"match\":\"en*0\",\"rate_kbps\":5000},"
                + "{\"match\":\"wwan0\",\"rate_kbps\":50}],"
                + "\"source\":\"control\"}}},\"metadata\":{\"reported\":{\"shaping\":{\"source\":"
                + "{\"timestamp\":1766560000}}}}}")
            .getBytes(StandardCharsets.UTF_8));
    GetUplinkShapingOutput output = shaping.get(ID);
    assertEquals(List.of(rule("enx*", 5000)), output.getRules());
    assertEquals(ShapingSource.CONTROL, output.getSource());
    assertEquals(Instant.ofEpochSecond(1766560000), output.getReportedAt());
    assertTrue(output.isConnected());
  }

  @Test
  void deviceWithoutShapingReportedIsUnavailable() {
    assertThrows(DeviceStateUnavailable.class, () -> shaping.get(ID));
    shadows.documents.put(
        THING + "/net",
        "{\"state\":{\"reported\":{\"interfaces\":{}}}}".getBytes(StandardCharsets.UTF_8));
    assertThrows(DeviceStateUnavailable.class, () -> shaping.get(ID));
    assertThrows(DeviceNotFound.class, () -> shaping.get("d-01NOSUCHDEVICE0000000000000"));
  }

  @Test
  void putsTheRulesInOrderAsTheDeviceTakesThem() {
    answers(
        "{\"rules\":[{\"match\":\"enx*\",\"rate_kbps\":5000},{\"match\":\"wwan0\","
            + "\"rate_kbps\":4000}],\"source\":\"control\"}");
    PutUplinkShapingOutput output =
        shaping.put(ID, List.of(rule("enx*", 5000), rule("wwan0", 4000)), null);
    assertEquals(ShapingControl.SET_COMMAND, commands.started.getLast().command());
    assertEquals(
        "{\"rules\":{\"set\":[{\"match\":\"enx*\",\"rate_kbps\":5000},"
            + "{\"match\":\"wwan0\",\"rate_kbps\":4000}]}}",
        rawArgs());
    assertEquals(List.of(rule("enx*", 5000), rule("wwan0", 4000)), output.getRules());
    assertEquals(ShapingSource.CONTROL, output.getSource());
  }

  @Test
  void resetsToTheDevicesConfiguredRules() {
    answers("{\"rules\":[{\"match\":\"*\",\"rate_kbps\":3000}],\"source\":\"config\"}");
    ResetUplinkShapingOutput output = shaping.reset(ID);
    assertEquals("{\"rules\":{\"configured\":{}}}", rawArgs());
    assertEquals(List.of(rule("*", 3000)), output.getRules());
    assertEquals(ShapingSource.CONFIG, output.getSource());
  }

  @Test
  void olderOrReadOnlyHeliosRefusesAndSilentOneIsUnreachable() {
    commands.answer(
        new Commands.Execution("FAILED", "UNKNOWN_COMMAND", "no command shaping.set", null));
    ShapingRefused refused = assertThrows(ShapingRefused.class, () -> shaping.reset(ID));
    assertEquals(ShapingRefusalReason.UNSUPPORTED, refused.getReason());
    commands.answer(
        new Commands.Execution("FAILED", "MODULE_UNAVAILABLE", "net isn't running", null));
    assertThrows(ShapingRefused.class, () -> shaping.put(ID, List.of(), null));
    commands.answer(new Commands.Execution("IN_PROGRESS", null, null, null));
    assertThrows(DeviceUnreachable.class, () -> shaping.put(ID, List.of(), null));
  }

  @Test
  void mapsAnUplinksQueueAndDropsWhatDoesntFit() {
    UplinkShaping applied =
        ShapingControl.uplink(
                ShadowJson.parse(
                    ("{\"rate_kbps\":5000,\"state\":\"applied\",\"queue\":\"htb\",\"control\":"
                            + "{\"sent_bytes\":1,\"backlog_bytes\":0,\"drops\":0},\"stream\":"
                            + "{\"sent_bytes\":9,\"backlog_bytes\":2}}")
                        .getBytes(StandardCharsets.UTF_8)))
            .orElseThrow();
    assertEquals(UplinkShapingState.APPLIED, applied.getState());
    assertEquals(ShapingQueue.HTB, applied.getQueue());
    assertEquals(
        ShapingClassStats.builder().sentBytes(1).backlogBytes(0).drops(0).build(),
        applied.getControl());
    assertEquals(null, applied.getStream(), "incomplete counters are left out");
    for (String bad :
        List.of(
            "{\"rate_kbps\":5000,\"state\":\"paused\"}",
            "{\"rate_kbps\":50,\"state\":\"applied\"}",
            "{\"state\":\"applied\"}",
            "\"applied\"")) {
      assertEquals(
          Optional.empty(),
          ShapingControl.uplink(ShadowJson.parse(bad.getBytes(StandardCharsets.UTF_8))),
          bad);
    }
  }

  private static ShapingRule auto(String match, int rate) {
    return ShapingRule.builder().match(match).rateKbps(rate).auto(true).build();
  }

  @Test
  void putsAutomaticRulesAndTheDelayThreshold() {
    answers(
        "{\"rules\":[{\"match\":\"wwan*\",\"rate_kbps\":500,\"auto\":true,"
            + "\"start_from_stream\":true,\"min_kbps\":500,\"max_kbps\":100000},"
            + "{\"match\":\"eth0\",\"rate_kbps\":20000}],\"source\":\"control\","
            + "\"delay_threshold_ms\":40,\"delay_threshold_source\":\"control\"}");
    ShapingRule wwan =
        auto("wwan*", 500).toBuilder().startFromStream(true).minKbps(500).maxKbps(100000).build();
    ShapingRule fixed = rule("eth0", 20000).toBuilder().auto(false).build();
    PutUplinkShapingOutput output = shaping.put(ID, List.of(wwan, fixed), 40);
    assertEquals(
        "{\"rules\":{\"set\":[{\"match\":\"wwan*\",\"rate_kbps\":500,\"auto\":true,"
            + "\"start_from_stream\":true,\"min_kbps\":500,\"max_kbps\":100000},"
            + "{\"match\":\"eth0\",\"rate_kbps\":20000}]},\"delay_threshold_ms\":40}",
        rawArgs(),
        "auto: false goes as a fixed rule, which any Helios with shaping takes");
    assertEquals(List.of(wwan, rule("eth0", 20000)), output.getRules());
    assertEquals(40, output.getDelayThresholdMs());
    assertEquals(ShapingSource.CONTROL, output.getDelayThresholdSource());
  }

  @Test
  void putWithoutThresholdLeavesItToTheDevice() {
    answers(
        "{\"rules\":[{\"match\":\"usb0\",\"rate_kbps\":3000,\"auto\":true}],"
            + "\"source\":\"control\",\"delay_threshold_ms\":30,"
            + "\"delay_threshold_source\":\"config\"}");
    PutUplinkShapingOutput output = shaping.put(ID, List.of(auto("usb0", 3000)), null);
    assertEquals(
        "{\"rules\":{\"set\":[{\"match\":\"usb0\",\"rate_kbps\":3000,\"auto\":true}]}}", rawArgs());
    assertEquals(30, output.getDelayThresholdMs());
    assertEquals(ShapingSource.CONFIG, output.getDelayThresholdSource());
  }

  @Test
  void resetAnswersTheConfiguredThresholdAndAnOlderDeviceNone() {
    answers(
        "{\"rules\":[],\"source\":\"config\",\"delay_threshold_ms\":25,"
            + "\"delay_threshold_source\":\"config\"}");
    ResetUplinkShapingOutput output = shaping.reset(ID);
    assertEquals(25, output.getDelayThresholdMs());
    assertEquals(ShapingSource.CONFIG, output.getDelayThresholdSource());
    answers("{\"rules\":[],\"source\":\"config\",\"delay_threshold_ms\":5}");
    output = shaping.reset(ID);
    assertNull(output.getDelayThresholdMs(), "out of range");
    assertNull(output.getDelayThresholdSource());
  }

  @Test
  void refusesAutomaticFieldsThatDontFitBeforeSending() {
    for (ShapingRule bad :
        List.of(
            rule("eth0", 5000).toBuilder().minKbps(500).build(),
            rule("eth0", 5000).toBuilder().auto(false).maxKbps(9000).build(),
            rule("eth0", 5000).toBuilder().startFromStream(true).build(),
            auto("eth0", 5000).toBuilder().minKbps(6000).build(),
            auto("eth0", 5000).toBuilder().maxKbps(4000).build())) {
      ShapingRefused refused =
          assertThrows(ShapingRefused.class, () -> shaping.put(ID, List.of(bad), null), "" + bad);
      assertEquals(ShapingRefusalReason.INVALID_RULE, refused.getReason());
    }
    assertTrue(commands.started.isEmpty(), "nothing is sent");
    answers("{\"rules\":[],\"source\":\"control\"}");
    shaping.put(
        ID, List.of(auto("eth0", 5000).toBuilder().minKbps(5000).maxKbps(5000).build()), null);
    assertEquals(1, commands.started.size(), "bounds equal to the rate fit");
  }

  @Test
  void heliosOlderThanAutomaticShapingRefusesItsFields() {
    commands.answer(
        new Commands.Execution("FAILED", "INVALID_MESSAGE", "unknown field `auto`", null));
    ShapingRefused refused =
        assertThrows(ShapingRefused.class, () -> shaping.put(ID, List.of(auto("eth0", 500)), null));
    assertEquals(ShapingRefusalReason.UNSUPPORTED, refused.getReason());
    commands.answer(
        new Commands.Execution(
            "FAILED", "INVALID_MESSAGE", "unknown field `delay_threshold_ms`", null));
    assertThrows(ShapingRefused.class, () -> shaping.put(ID, List.of(), 40));
    commands.answer(new Commands.Execution("FAILED", "INVALID_MESSAGE", "odd", null));
    assertThrows(
        IllegalStateException.class,
        () -> shaping.put(ID, List.of(rule("eth0", 500)), null),
        "a fixed rule it refuses is the cloud's fault");
  }

  @Test
  void getsAutomaticRulesAndDropsAutoFieldsOfFixedOnes() {
    shadows.documents.put(
        THING + "/net",
        ("{\"state\":{\"reported\":{\"shaping\":{\"rules\":["
                + "{\"match\":\"usb0\",\"rate_kbps\":3000,\"auto\":true,"
                + "\"start_from_stream\":false,\"min_kbps\":50,\"max_kbps\":9000},"
                + "{\"match\":\"eth0\",\"rate_kbps\":3000,\"auto\":false,\"min_kbps\":500}],"
                + "\"source\":\"config\",\"delay_threshold_ms\":30}}}}")
            .getBytes(StandardCharsets.UTF_8));
    GetUplinkShapingOutput output = shaping.get(ID);
    assertEquals(
        List.of(auto("usb0", 3000).toBuilder().maxKbps(9000).build(), rule("eth0", 3000)),
        output.getRules());
    assertEquals(30, output.getDelayThresholdMs());
    assertEquals(ShapingSource.CONFIG, output.getDelayThresholdSource());
  }

  @Test
  void mapsAnAutomaticUplinksControllerAndDropsOneThatDoesntFit() {
    UplinkShaping shaped =
        ShapingControl.uplink(
                ShadowJson.parse(
                    ("{\"rate_kbps\":3600,\"state\":\"applied\",\"auto\":{\"start_kbps\":3750,"
                            + "\"min_kbps\":500,\"max_kbps\":100000,\"phase\":\"tracking\","
                            + "\"signal\":\"srtla\",\"delay_ms\":12,\"baseline_ms\":48}}")
                        .getBytes(StandardCharsets.UTF_8)))
            .orElseThrow();
    assertEquals(
        UplinkShapingAuto.builder()
            .startKbps(3750)
            .minKbps(500)
            .maxKbps(100000)
            .phase(ShapingAutoPhase.TRACKING)
            .signal(ShapingAutoSignal.SRTLA)
            .delayMs(12)
            .baselineMs(48)
            .build(),
        shaped.getAuto());
    for (String bad :
        List.of(
            "{\"start_kbps\":500,\"min_kbps\":500,\"max_kbps\":9000,\"phase\":\"warp\","
                + "\"signal\":\"none\"}",
            "{\"start_kbps\":500,\"min_kbps\":500,\"max_kbps\":9000,\"phase\":\"fast_start\","
                + "\"signal\":\"icmp\"}",
            "{\"start_kbps\":50,\"min_kbps\":500,\"max_kbps\":9000,\"phase\":\"fast_start\","
                + "\"signal\":\"none\"}",
            "{\"min_kbps\":500,\"max_kbps\":9000,\"phase\":\"fast_start\",\"signal\":\"none\"}")) {
      UplinkShaping uplink =
          ShapingControl.uplink(
                  ShadowJson.parse(
                      ("{\"rate_kbps\":500,\"state\":\"applied\",\"auto\":" + bad + "}")
                          .getBytes(StandardCharsets.UTF_8)))
              .orElseThrow();
      assertNull(uplink.getAuto(), bad);
    }
  }
}
