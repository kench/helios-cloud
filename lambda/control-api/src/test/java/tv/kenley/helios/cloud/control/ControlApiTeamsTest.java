package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static tv.kenley.helios.cloud.control.TeamAccessTest.ADMIN;
import static tv.kenley.helios.cloud.control.TeamAccessTest.CREW;
import static tv.kenley.helios.cloud.control.TeamAccessTest.GUESTS;
import static tv.kenley.helios.cloud.control.TeamAccessTest.scope;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tv.kenley.helios.cloud.common.RestJson;
import tv.kenley.helios.cloud.control.model.DeviceRole;
import tv.kenley.helios.cloud.control.model.DeviceStatus;
import tv.kenley.helios.cloud.control.model.DeviceSummary;

/** The Control API's team access decisions (Helios LLD 16, section 9). */
final class ControlApiTeamsTest {
  static final String ID = DeviceDirectoryTest.ID;
  static final String OTHER = "d-01KXQ0000000000000000000ZZ";
  static final String BASE = "/v1/control/devices/" + ID;
  static final String USER = "https://id.twitch.tv/oauth2#12345";
  static final String READ = "https://helios-control.services.kenley.tv/read";

  private DeviceDirectory devices;
  private final List<String> audit = new ArrayList<>();
  private final List<String> errors = new ArrayList<>();

  private static DeviceSummary device(String id) {
    return DeviceSummary.builder()
        .deviceId(id)
        .thingName(DeviceDirectoryTest.THING)
        .role(DeviceRole.TRANSCODER)
        .status(DeviceStatus.ACTIVE)
        .build();
  }

  @BeforeEach
  void setUp() {
    devices = mock(DeviceDirectory.class);
    when(devices.get(ID)).thenReturn(Optional.of(device(ID)));
    when(devices.rename(ID, null)).thenReturn(Optional.of(device(ID)));
    // CREW may change ID, GUESTS may only read it; nobody has OTHER.
    when(devices.access(ID)).thenReturn(Optional.of(Map.of(CREW, "write", GUESTS, "read")));
    when(devices.access(OTHER)).thenReturn(Optional.of(Map.of()));
    when(devices.list(null, 50))
        .thenReturn(
            new DeviceDirectory.Page(
                List.of(device(ID), device(OTHER)),
                Map.of(ID, Map.of(GUESTS, "read"), OTHER, Map.of()),
                null));
  }

  private ControlApi api(TeamAccess.Mode mode) {
    WifiControlTest.FakeCommands commands = new WifiControlTest.FakeCommands();
    ControlServiceTest.FakeShadows shadows = new ControlServiceTest.FakeShadows();
    CommandRunner runner = new CommandRunner(commands, Clock.systemUTC(), duration -> {});
    return new ControlApi(
        ControlServiceTest.service(
            devices, shadows, commands, new StreamCommandsTest.MemorySettings()),
        new WifiControl(devices, shadows, commands, Clock.systemUTC(), duration -> {}),
        new HotspotControl(devices, shadows, commands, Clock.systemUTC(), duration -> {}),
        new PowerControl(devices, runner),
        new CameraControl(devices, shadows, runner),
        new ShapingControl(devices, shadows, runner),
        null,
        null,
        devices,
        new TeamAccess(mode, ADMIN),
        audit::add,
        errors::add,
        Clock.fixed(Instant.parse("2026-12-31T18:00:00Z"), ZoneOffset.UTC));
  }

  private static RestJson.Request token(String method, String path, String... teams) {
    List<String> scopes = new ArrayList<>(List.of(READ));
    for (String team : teams) {
      scopes.add(scope(team));
    }
    return new RestJson.Request(
        method, path, new byte[0], "198.51.100.7", "req-1", USER, List.copyOf(scopes));
  }

  private String lastAudit() {
    return audit.get(audit.size() - 1);
  }

  @Test
  void teamsWithReadMayRead() {
    RestJson.Response response =
        api(TeamAccess.Mode.ON).handle(token("GET", BASE, GUESTS), Map.of());
    assertEquals(200, response.status());
    assertTrue(lastAudit().contains("\"teams\":[\"" + GUESTS + "\"]"), lastAudit());
    assertTrue(lastAudit().contains("\"teamAccess\":\"on\""), lastAudit());
    assertTrue(
        lastAudit().contains("\"access\":\"allowed\",\"grantedBy\":[\"" + GUESTS + "\"]"),
        lastAudit());
  }

  @Test
  void teamsWithWriteMayChange() {
    RestJson.Response response =
        api(TeamAccess.Mode.ON).handle(token("DELETE", BASE + "/name", CREW), Map.of());
    assertEquals(200, response.status());
    assertTrue(lastAudit().contains("\"grantedBy\":[\"" + CREW + "\"]"), lastAudit());
  }

  @Test
  void devicesTheCallerCantReadAreNotFound() {
    RestJson.Response response =
        api(TeamAccess.Mode.ON)
            .handle(token("GET", "/v1/control/devices/" + OTHER, CREW), Map.of());
    assertEquals(404, response.status());
    assertEquals("DeviceNotFound", response.headers().get("X-Amzn-Errortype"));
    assertTrue(lastAudit().contains("\"access\":\"denied\",\"grantedBy\":[]"), lastAudit());
    assertTrue(lastAudit().contains("\"result\":\"DeviceNotFound\""), lastAudit());
    verify(devices, never()).get(OTHER);
  }

  @Test
  void devicesTheCallerMayOnlyReadCantBeChanged() {
    RestJson.Response response =
        api(TeamAccess.Mode.ON).handle(token("DELETE", BASE + "/name", GUESTS), Map.of());
    assertEquals(403, response.status());
    assertEquals("AccessDenied", response.headers().get("X-Amzn-Errortype"));
    assertTrue(lastAudit().contains("\"result\":\"AccessDenied\""), lastAudit());
    verify(devices, never()).rename(any(), any());
  }

  @Test
  void tokensWithoutTeamsMayUseNothing() {
    assertEquals(404, api(TeamAccess.Mode.ON).handle(token("GET", BASE), Map.of()).status());
    assertTrue(lastAudit().contains("\"teams\":[]"), lastAudit());
  }

  @Test
  void theAdminTeamMayUseEveryDevice() {
    RestJson.Response response =
        api(TeamAccess.Mode.ON).handle(token("DELETE", BASE + "/name", ADMIN), Map.of());
    assertEquals(200, response.status());
    assertTrue(lastAudit().contains("\"grantedBy\":[\"" + ADMIN + "\"]"), lastAudit());
  }

  @Test
  void missingDevicesAreNotFoundForEveryone() {
    String missing = "d-01KXQ0000000000000000000YY";
    when(devices.access(missing)).thenReturn(Optional.empty());
    when(devices.get(missing)).thenReturn(Optional.empty());
    ControlApi api = api(TeamAccess.Mode.ON);
    assertEquals(
        404, api.handle(token("GET", "/v1/control/devices/" + missing, CREW), Map.of()).status());
    assertEquals(
        404, api.handle(token("GET", "/v1/control/devices/" + missing, ADMIN), Map.of()).status());
  }

  @Test
  void malformedDeviceIdsArentLookedUp() {
    RestJson.Response response =
        api(TeamAccess.Mode.ON).handle(token("GET", "/v1/control/devices/nope", CREW), Map.of());
    assertEquals(404, response.status());
    verify(devices, never()).access("nope");
  }

  @Test
  void logModeDecidesButLetsEverythingThrough() {
    ControlApi api = api(TeamAccess.Mode.LOG);
    assertEquals(200, api.handle(token("DELETE", BASE + "/name", GUESTS), Map.of()).status());
    assertTrue(lastAudit().contains("\"teamAccess\":\"log\""), lastAudit());
    assertTrue(lastAudit().contains("\"access\":\"denied\""), lastAudit());
    assertTrue(lastAudit().contains("\"result\":\"ok\""), lastAudit());

    RestJson.Response list = api.handle(token("GET", "/v1/control/devices", GUESTS), Map.of());
    assertTrue(list.body().contains(OTHER), list.body());
  }

  @Test
  void listsOnlyTheDevicesTheCallerMayRead() {
    RestJson.Response response =
        api(TeamAccess.Mode.ON).handle(token("GET", "/v1/control/devices", GUESTS), Map.of());
    assertEquals(200, response.status());
    assertTrue(response.body().contains(ID), response.body());
    assertFalse(response.body().contains(OTHER), response.body());
    assertFalse(lastAudit().contains("\"access\""), lastAudit());

    RestJson.Response admin =
        api(TeamAccess.Mode.ON).handle(token("GET", "/v1/control/devices", ADMIN), Map.of());
    assertTrue(admin.body().contains(OTHER), admin.body());
  }

  @Test
  void offModeAndSignedRequestsArentChecked() {
    assertEquals(
        200, api(TeamAccess.Mode.OFF).handle(token("DELETE", BASE + "/name"), Map.of()).status());
    assertFalse(lastAudit().contains("\"teams\""), lastAudit());

    RestJson.Response signed =
        api(TeamAccess.Mode.ON)
            .handle(
                new RestJson.Request(
                    "DELETE",
                    BASE + "/name",
                    new byte[0],
                    "198.51.100.7",
                    "req-2",
                    ControlApiTest.CALLER),
                Map.of());
    assertEquals(200, signed.status());
    assertFalse(lastAudit().contains("\"teams\""), lastAudit());
    verify(devices, never()).access(ID);
  }
}
