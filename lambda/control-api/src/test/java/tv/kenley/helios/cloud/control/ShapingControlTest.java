package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import tv.kenley.helios.cloud.control.model.ShapingClassStats;
import tv.kenley.helios.cloud.control.model.ShapingQueue;
import tv.kenley.helios.cloud.control.model.ShapingRefusalReason;
import tv.kenley.helios.cloud.control.model.ShapingRefused;
import tv.kenley.helios.cloud.control.model.ShapingRule;
import tv.kenley.helios.cloud.control.model.ShapingSource;
import tv.kenley.helios.cloud.control.model.UplinkShaping;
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
        shaping.put(ID, List.of(rule("enx*", 5000), rule("wwan0", 4000)));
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
    assertThrows(ShapingRefused.class, () -> shaping.put(ID, List.of()));
    commands.answer(new Commands.Execution("IN_PROGRESS", null, null, null));
    assertThrows(DeviceUnreachable.class, () -> shaping.put(ID, List.of()));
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
}
