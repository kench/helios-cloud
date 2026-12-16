package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.DevicePowerAction;
import tv.kenley.helios.cloud.control.model.DevicePowerInput;
import tv.kenley.helios.cloud.control.model.DevicePowerOutput;
import tv.kenley.helios.cloud.control.model.DevicePowerRefused;
import tv.kenley.helios.cloud.control.model.DeviceRole;
import tv.kenley.helios.cloud.control.model.DeviceStatus;
import tv.kenley.helios.cloud.control.model.DeviceSummary;
import tv.kenley.helios.cloud.control.model.DeviceUnreachable;

class PowerControlTest {
  static final String ID = DeviceDirectoryTest.ID;
  static final String THING = DeviceDirectoryTest.THING;

  private WifiControlTest.FakeCommands commands;
  private WifiControlTest.Moving clock;
  private PowerControl power;

  @BeforeEach
  void setUp() {
    commands = new WifiControlTest.FakeCommands();
    clock = new WifiControlTest.Moving();
    DeviceDirectory devices = mock(DeviceDirectory.class);
    when(devices.get(ID))
        .thenReturn(
            Optional.of(
                DeviceSummary.builder()
                    .deviceId(ID)
                    .thingName(THING)
                    .role(DeviceRole.SCANNER)
                    .status(DeviceStatus.ACTIVE)
                    .build()));
    power =
        new PowerControl(
            devices,
            new CommandRunner(commands, clock, duration -> clock.now = clock.now.plus(duration)));
  }

  private static DevicePowerInput input(Boolean force) {
    DevicePowerInput.Builder builder = DevicePowerInput.builder().deviceId(ID);
    if (force != null) {
      builder.force(force);
    }
    return builder.build();
  }

  private void accepts(String action) {
    commands.answer(
        new Commands.Execution(
            "SUCCEEDED",
            null,
            null,
            "{\"accepted\":true,\"at\":\"2026-11-22T21:00:05.250Z\",\"action\":\""
                + action
                + "\"}"));
  }

  @Test
  void rebootsWithTheDevicesTime() {
    accepts("reboot");
    DevicePowerOutput output = power.reboot(input(null));
    assertEquals(DevicePowerAction.REBOOT, output.getAction());
    assertEquals(Instant.parse("2026-11-22T21:00:05.250Z"), output.getAt());
    WifiControlTest.FakeCommands.Started started = commands.started.getLast();
    assertEquals(THING, started.thing());
    assertEquals(PowerControl.REBOOT_COMMAND, started.command());
    assertEquals(CommandRunner.TIMEOUT_SECONDS, started.timeout());
    assertEquals(Optional.of(false), ShadowJson.bool(commands.args(), "force"));
  }

  @Test
  void powersOffWithForce() {
    accepts("poweroff");
    DevicePowerOutput output = power.powerOff(input(true));
    assertEquals(DevicePowerAction.POWEROFF, output.getAction());
    assertEquals(PowerControl.POWEROFF_COMMAND, commands.started.getLast().command());
    assertEquals(Optional.of(true), ShadowJson.bool(commands.args(), "force"));
  }

  @Test
  void answersWithTheActionAlreadyOnItsWay() {
    // A reboot is on its way: the power-off gets the reboot's answer.
    accepts("reboot");
    assertEquals(DevicePowerAction.REBOOT, power.powerOff(input(false)).getAction());
  }

  @Test
  void refusesWhileStreamsAreLive() {
    commands.answer(
        new Commands.Execution(
            "SUCCEEDED", null, null, "{\"accepted\":false,\"live_streams\":[\"cam\",\"pocket\"]}"));
    DevicePowerRefused refused =
        assertThrows(DevicePowerRefused.class, () -> power.reboot(input(false)));
    assertEquals("streams_live", refused.getReason());
    assertEquals(List.of("cam", "pocket"), refused.getLiveStreams());
  }

  @Test
  void refusesWhenHeliosHasNoPowerCommands() {
    commands.answer(new Commands.Execution("FAILED", "UNKNOWN_COMMAND", "no module power", null));
    DevicePowerRefused refused =
        assertThrows(DevicePowerRefused.class, () -> power.powerOff(input(null)));
    assertEquals("unsupported", refused.getReason());
    assertTrue(refused.getMessage().contains("no module power"), refused.getMessage());
  }

  @Test
  void failsOnOtherErrorsAndBadAnswers() {
    commands.answer(new Commands.Execution("FAILED", "INTERNAL", "can't leave the request", null));
    assertThrows(IllegalStateException.class, () -> power.reboot(input(null)));
    commands.answer(new Commands.Execution("FAILED", null, null, null));
    assertThrows(IllegalStateException.class, () -> power.reboot(input(null)));
    commands.answer(
        new Commands.Execution(
            "SUCCEEDED", null, null, "{\"accepted\":true,\"action\":\"reboot\"}"));
    assertThrows(IllegalStateException.class, () -> power.reboot(input(null)));
    commands.answer(
        new Commands.Execution(
            "SUCCEEDED", null, null, "{\"accepted\":true,\"at\":\"soon\",\"action\":\"reboot\"}"));
    assertThrows(IllegalStateException.class, () -> power.reboot(input(null)));
    commands.answer(
        new Commands.Execution(
            "SUCCEEDED", null, null, "{\"accepted\":true,\"at\":\"2026-11-22T21:00:05Z\"}"));
    assertThrows(IllegalStateException.class, () -> power.reboot(input(null)));
  }

  @Test
  void isUnreachableWhenTheDeviceDoesntAnswerAndDoesntRetry() {
    commands.answer(new Commands.Execution("IN_PROGRESS", null, null, null));
    assertThrows(DeviceUnreachable.class, () -> power.reboot(input(null)));
    assertEquals(1, commands.started.size(), "sent once, never again");
  }

  @Test
  void needsTheDeviceToExist() {
    assertThrows(
        DeviceNotFound.class,
        () -> power.reboot(DevicePowerInput.builder().deviceId("d-unknown").build()));
    assertTrue(commands.started.isEmpty());
  }

  /** The contract's power vectors: the cloud sends valid arguments only. */
  @Test
  void sendsOnlyArgumentsTheContractCallsValid() throws Exception {
    String path = System.getProperty("helios.contract.powerVectors");
    List<ObjectNode> cases =
        Node.parse(Files.readString(Path.of(path)))
            .expectObjectNode()
            .expectArrayMember("cases")
            .getElementsAs(ObjectNode.class);
    assertFalse(cases.isEmpty(), "the contract's power vectors are missing");
    for (String command : List.of(PowerControl.REBOOT_COMMAND, PowerControl.POWEROFF_COMMAND)) {
      for (Boolean force : new Boolean[] {null, false, true}) {
        Node sent = Node.parse(ShadowJson.write(PowerControl.args(input(force))));
        boolean valid =
            cases.stream()
                .anyMatch(c ->
                    c.expectStringMember("command").getValue().equals(command)
                        && c.expectBooleanMember("valid").getValue()
                        && c.expectMember("args").equals(sent));
        assertTrue(valid, command + " with force " + force + " sends " + Node.printJson(sent));
      }
    }
  }
}
