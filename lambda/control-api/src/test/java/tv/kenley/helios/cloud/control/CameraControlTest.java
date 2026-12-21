package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import tv.kenley.helios.cloud.control.model.CameraCommandOutput;
import tv.kenley.helios.cloud.control.model.CameraNotFound;
import tv.kenley.helios.cloud.control.model.CameraRefusalReason;
import tv.kenley.helios.cloud.control.model.CameraRefused;
import tv.kenley.helios.cloud.control.model.CameraSummary;
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.DeviceRole;
import tv.kenley.helios.cloud.control.model.DeviceStateUnavailable;
import tv.kenley.helios.cloud.control.model.DeviceStatus;
import tv.kenley.helios.cloud.control.model.DeviceSummary;
import tv.kenley.helios.cloud.control.model.DeviceUnreachable;
import tv.kenley.helios.cloud.control.model.ListCamerasOutput;
import tv.kenley.helios.cloud.control.model.PutCameraInput;

class CameraControlTest {
  static final String ID = DeviceDirectoryTest.ID;
  static final String THING = DeviceDirectoryTest.THING;

  private ControlServiceTest.FakeShadows shadows;
  private WifiControlTest.FakeCommands commands;
  private CameraControl cameras;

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
                    .connectionChangedAt(Instant.parse("2026-12-21T06:00:00Z"))
                    .build()));
    cameras =
        new CameraControl(
            devices,
            shadows,
            new CommandRunner(commands, clock, duration -> clock.now = clock.now.plus(duration)));
  }

  private void reports(String reported) {
    shadows.documents.put(
        THING + "/ptz",
        ("{\"state\":{\"reported\":" + reported + "}}").getBytes(StandardCharsets.UTF_8));
  }

  /** The JSON the last command was sent with, as the runner wrote it. */
  private String rawArgs() {
    return new String(
        Base64.getDecoder().decode(commands.started.getLast().args()), StandardCharsets.UTF_8);
  }

  private void answers(String result) {
    commands.answer(new Commands.Execution("SUCCEEDED", null, null, result));
  }

  @Test
  void listsTheReportedCamerasInIdOrderWithTheConnection() {
    reports(
        "{\"cameras\":{\"stage-left\":{\"name\":\"Stage left\",\"address\":\"192.168.5.40\","
            + "\"port\":52381},\"lectern\":{\"name\":\"\\nbad\",\"address\":\"fd12::40\","
            + "\"port\":1259},\"no-port\":{\"address\":\"192.168.5.42\"}}}");
    ListCamerasOutput output = cameras.list(ID);
    assertEquals(
        List.of(
            CameraSummary.builder().cameraId("lectern").address("fd12::40").port(1259).build(),
            CameraSummary.builder()
                .cameraId("stage-left")
                .name("Stage left")
                .address("192.168.5.40")
                .port(52381)
                .build()),
        output.getCameras());
    assertTrue(output.isConnected());
  }

  @Test
  void deviceWithoutCamerasReportedIsUnavailable() {
    assertThrows(DeviceStateUnavailable.class, () -> cameras.list(ID));
    reports("{\"something\":1}");
    assertThrows(DeviceStateUnavailable.class, () -> cameras.list(ID));
    assertThrows(DeviceNotFound.class, () -> cameras.list("d-01NOSUCHDEVICE0000000000000"));
  }

  @Test
  void putsCameraWithEveryArgument() {
    answers("{\"accepted\":true}");
    CameraSummary camera =
        cameras
            .put(
                PutCameraInput.builder()
                    .deviceId(ID)
                    .cameraId("stage-left")
                    .name("Stage left")
                    .address("192.168.5.40")
                    .build())
            .getCamera();
    assertEquals(52381, camera.getPort());
    assertEquals(CameraControl.SET_COMMAND, commands.started.getLast().command());
    assertEquals(
        "{\"camera_id\":\"stage-left\",\"name\":\"Stage left\",\"address\":\"192.168.5.40\","
            + "\"port\":52381}",
        rawArgs());
  }

  @Test
  void leavesTheNameOutWhenThereIsNone() {
    answers("{\"accepted\":true}");
    CameraSummary camera =
        cameras
            .put(
                PutCameraInput.builder()
                    .deviceId(ID)
                    .cameraId("cam")
                    .address("fd12::40")
                    .port(1259)
                    .build())
            .getCamera();
    assertNull(camera.getName());
    assertFalse(ShadowJson.has(commands.args(), "name"));
  }

  @Test
  void theDevicesRefusalsBecomeCameraRefused() {
    for (String[] refusal :
        new String[][] {
          {"too_many", "TOO_MANY"},
          {"invalid_address", "INVALID_ADDRESS"},
          {"not_local", "NOT_LOCAL"},
          {"no_answer", "NO_ANSWER"},
          {"camera_error", "CAMERA_ERROR"}
        }) {
      answers("{\"accepted\":false,\"reason\":\"" + refusal[0] + "\"}");
      CameraRefused refused =
          assertThrows(CameraRefused.class, () -> cameras.recall(ID, "stage-left", 3));
      assertEquals(CameraRefusalReason.from(refusal[0]), refused.getReason(), refusal[0]);
    }
  }

  @Test
  void unknownCameraIsNotFound() {
    answers("{\"accepted\":false,\"reason\":\"unknown_camera\"}");
    assertThrows(CameraNotFound.class, () -> cameras.home(ID, "nope"));
  }

  @Test
  void olderHeliosIsUnsupported() {
    commands.answer(
        new Commands.Execution("FAILED", "UNKNOWN_COMMAND", "no command ptz.home", null));
    CameraRefused refused = assertThrows(CameraRefused.class, () -> cameras.home(ID, "cam"));
    assertEquals(CameraRefusalReason.UNSUPPORTED, refused.getReason());
  }

  @Test
  void deviceThatDoesntAnswerIsUnreachable() {
    assertThrows(DeviceUnreachable.class, () -> cameras.save(ID, "cam", 1));
  }

  @Test
  void movesAnswerWithTheCamerasTime() {
    answers("{\"accepted\":true,\"at\":\"2026-12-21T07:00:00.120Z\"}");
    CameraCommandOutput saved = cameras.save(ID, "cam", 7);
    assertEquals(Instant.parse("2026-12-21T07:00:00.120Z"), saved.getAt());
    assertEquals(CameraControl.SAVE_COMMAND, commands.started.getLast().command());
    assertEquals("{\"camera_id\":\"cam\",\"preset\":7}", rawArgs());

    answers("{\"accepted\":true,\"at\":\"2026-12-21T07:00:01Z\"}");
    cameras.home(ID, "cam");
    assertEquals("{\"camera_id\":\"cam\"}", rawArgs());
  }

  @Test
  void acceptedMoveWithoutTimeIsAnError() {
    answers("{\"accepted\":true}");
    assertThrows(IllegalStateException.class, () -> cameras.recall(ID, "cam", 1));
  }

  @Test
  void deletesCamera() {
    answers("{\"removed\":true}");
    assertTrue(cameras.delete(ID, "cam").isRemoved());
    answers("{\"removed\":false}");
    assertFalse(cameras.delete(ID, "cam").isRemoved());
    assertEquals(CameraControl.REMOVE_COMMAND, commands.started.getLast().command());
  }
}
