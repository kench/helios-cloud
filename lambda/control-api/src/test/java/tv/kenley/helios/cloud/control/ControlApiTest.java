package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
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
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.DeviceRole;
import tv.kenley.helios.cloud.control.model.DeviceStatus;
import tv.kenley.helios.cloud.control.model.DeviceSummary;
import tv.kenley.helios.cloud.control.model.GetStreamMetricsInput;
import tv.kenley.helios.cloud.control.model.GetStreamMetricsOutput;
import tv.kenley.helios.cloud.control.model.ListDeviceLocationsInput;
import tv.kenley.helios.cloud.control.model.ListDeviceLocationsOutput;
import tv.kenley.helios.cloud.control.model.ListStreamSessionsInput;
import tv.kenley.helios.cloud.control.model.ListStreamSessionsOutput;
import tv.kenley.helios.cloud.control.model.MetricsStep;
import tv.kenley.helios.cloud.control.model.NetworkLocation;
import tv.kenley.helios.cloud.control.model.NetworkLocationResult;
import tv.kenley.helios.cloud.control.model.StreamSession;
import tv.kenley.helios.cloud.control.model.StreamSessionNotFound;

class ControlApiTest {
  static final String ID = DeviceDirectoryTest.ID;
  static final String BASE = "/v1/control/devices/" + ID;
  static final String CALLER = "arn:aws:sts::857247606239:assumed-role/helios-operator/kenley";

  private ControlServiceTest.FakeShadows shadows;
  private DeviceDirectory devices;
  private final List<String> audit = new ArrayList<>();
  private final List<String> errors = new ArrayList<>();
  private ControlApi api;
  private final StreamMetricsReader metrics = mock(StreamMetricsReader.class);
  private final LocationHistoryReader locations = mock(LocationHistoryReader.class);
  private final WifiControlTest.FakeCommands commands = new WifiControlTest.FakeCommands();
  private final StreamCommandsTest.MemorySettings settings =
      new StreamCommandsTest.MemorySettings();

  @BeforeEach
  void setUp() {
    shadows = new ControlServiceTest.FakeShadows();
    shadows.documents.put(
        DeviceDirectoryTest.THING + "/stream",
        StreamShadowTest.fixture("stream-shadow-control.json"));
    devices = mock(DeviceDirectory.class);
    when(devices.get(ID))
        .thenReturn(
            Optional.of(
                DeviceSummary.builder()
                    .deviceId(ID)
                    .thingName(DeviceDirectoryTest.THING)
                    .role(DeviceRole.TRANSCODER)
                    .status(DeviceStatus.ACTIVE)
                    .build()));
    when(devices.list(null, 2)).thenReturn(new DeviceDirectory.Page(List.of(), Map.of(), null));
    api = api(ControlServiceTest.service(devices, shadows, commands, settings));
  }

  private ControlApi api(ControlService service) {
    return new ControlApi(
        service,
        new WifiControl(devices, shadows, commands, Clock.systemUTC(), duration -> {}),
        new HotspotControl(devices, shadows, commands, Clock.systemUTC(), duration -> {}),
        new PowerControl(devices, new CommandRunner(commands, Clock.systemUTC(), duration -> {})),
        new CameraControl(
            devices, shadows, new CommandRunner(commands, Clock.systemUTC(), duration -> {})),
        new ShapingControl(
            devices, shadows, new CommandRunner(commands, Clock.systemUTC(), duration -> {})),
        metrics,
        locations,
        devices,
        new TeamAccess(TeamAccess.Mode.OFF, null),
        audit::add,
        errors::add,
        Clock.fixed(Instant.parse("2026-11-21T23:00:00Z"), ZoneOffset.UTC));
  }

  private RestJson.Response call(String method, String path, String body) {
    return call(method, path, body, Map.of());
  }

  private RestJson.Response call(
      String method, String path, String body, Map<String, String> query) {
    return api.handle(
        new RestJson.Request(
            method, path, body.getBytes(StandardCharsets.UTF_8), "198.51.100.7", "req-1", CALLER),
        query);
  }

  @Test
  void routesEveryOperation() {
    Map<String, String[]> routes =
        Map.of(
            "ListDevices", new String[] {"GET", "/v1/control/devices"},
            "GetDevice", new String[] {"GET", BASE},
            "ListInputs", new String[] {"GET", BASE + "/inputs"},
            "ListProfiles", new String[] {"GET", BASE + "/profiles"},
            "ListStreams", new String[] {"GET", BASE + "/streams"},
            "GetStream", new String[] {"GET", BASE + "/streams/pocket"},
            "UpdateStream", new String[] {"PATCH", BASE + "/streams/pocket"},
            "StartStream", new String[] {"POST", BASE + "/streams/pocket/start"},
            "StopStream", new String[] {"POST", BASE + "/streams/pocket/stop"},
            "SetStreamDestination", new String[] {"PUT", BASE + "/streams/pocket/destination"});
    routes.forEach((operation, route) ->
        assertEquals(operation, ControlApi.route(route[0], route[1]).orElseThrow().operation()));
    for (String[] wifi :
        new String[][] {
          {"GET", "ListWifiNetworks"}, {"PUT", "SetWifiNetwork"}, {"DELETE", "DeleteWifiNetwork"}
        }) {
      ControlApi.Route route = ControlApi.route(wifi[0], BASE + "/wifi/networks").orElseThrow();
      assertEquals(wifi[1], route.operation());
      assertEquals(ID, route.deviceId());
    }
    assertEquals(ID, ControlApi.route("GET", BASE + "/streams/pocket").orElseThrow().deviceId());
    assertEquals(
        "pocket", ControlApi.route("GET", BASE + "/streams/pocket").orElseThrow().streamId());
    assertEquals(
        "GetDeviceLocation", ControlApi.route("GET", BASE + "/location").orElseThrow().operation());
    assertEquals(
        "GetDeviceUplinks", ControlApi.route("GET", BASE + "/uplinks").orElseThrow().operation());
    assertEquals(
        "RebootDevice", ControlApi.route("POST", BASE + "/reboot").orElseThrow().operation());
    assertEquals(
        "PowerOffDevice", ControlApi.route("POST", BASE + "/power-off").orElseThrow().operation());
    assertTrue(ControlApi.route("GET", BASE + "/reboot").isEmpty(), "reboot is POST only");
    for (String[] name :
        new String[][] {{"PUT", "SetDeviceName"}, {"DELETE", "DeleteDeviceName"}}) {
      ControlApi.Route route = ControlApi.route(name[0], BASE + "/name").orElseThrow();
      assertEquals(name[1], route.operation());
      assertEquals(ID, route.deviceId());
    }
    assertTrue(ControlApi.route("GET", BASE + "/name").isEmpty(), "GetDevice has it");
    assertTrue(ControlApi.route("DELETE", BASE).isEmpty());
    ControlApi.Route status =
        ControlApi.route("GET", BASE + "/streams/pocket/status").orElseThrow();
    assertEquals("GetStreamStatus", status.operation());
    assertEquals("pocket", status.streamId());
    assertTrue(ControlApi.route("POST", BASE + "/streams/pocket/status").isEmpty());
    assertEquals(
        "ListStreamSessions",
        ControlApi.route("GET", BASE + "/streams/pocket/sessions").orElseThrow().operation());
    ControlApi.Route metricsRoute =
        ControlApi.route("GET", BASE + "/streams/pocket/metrics").orElseThrow();
    assertEquals("GetStreamMetrics", metricsRoute.operation());
    assertEquals("pocket", metricsRoute.streamId());
    assertEquals(
        "ListDeviceLocations",
        ControlApi.route("GET", BASE + "/locations").orElseThrow().operation());
    assertTrue(ControlApi.route("DELETE", BASE + "/locations").isEmpty());
    assertEquals(404, call("GET", "/v1/admin/devices", "").status());
    assertTrue(audit.isEmpty(), "unknown routes aren't operations");
  }

  @Test
  void readsStreamMetricsWithTheirQuery() {
    String session = "01JDA0000000000000000000S1";
    StreamSession summary =
        StreamSession.builder()
            .sessionId(session)
            .streamId("pocket")
            .startedAt(Instant.parse("2026-12-28T20:00:00Z"))
            .lastWindowAt(Instant.parse("2026-12-28T20:00:10Z"))
            .windowsReceived(1)
            .windowsMissing(0)
            .windowsAvailable(true)
            .liveSeconds(10)
            .links(List.of())
            .build();
    GetStreamMetricsInput expected =
        GetStreamMetricsInput.builder()
            .deviceId(ID)
            .streamId("pocket")
            .sessionId(session)
            .windows(true)
            .afterSeq(41L)
            .step(MetricsStep.ONE_MINUTE)
            .nextToken("t")
            .maxResults(100)
            .build();
    when(metrics.get(expected))
        .thenReturn(GetStreamMetricsOutput.builder().session(summary).windows(List.of()).build());
    when(metrics.list(
            ListStreamSessionsInput.builder()
                .deviceId(ID)
                .streamId("pocket")
                .maxResults(5)
                .build()))
        .thenReturn(ListStreamSessionsOutput.builder().sessions(List.of(summary)).build());

    RestJson.Response got =
        call(
            "GET",
            BASE + "/streams/pocket/metrics",
            "",
            Map.of(
                "sessionId", session,
                "windows", "true",
                "afterSeq", "41",
                "step", "1m",
                "nextToken", "t",
                "maxResults", "100"));
    assertEquals(200, got.status());
    assertTrue(got.body().contains("\"windows\":[]"), got.body());
    assertTrue(audit.getLast().contains("\"operation\":\"GetStreamMetrics\""), audit.getLast());
    RestJson.Response listed =
        call("GET", BASE + "/streams/pocket/sessions", "", Map.of("maxResults", "5"));
    assertEquals(200, listed.status());
    assertTrue(listed.body().contains(session), listed.body());
    assertTrue(audit.getLast().contains("\"operation\":\"ListStreamSessions\""));
  }

  @Test
  void readsLocationHistoryWithItsQuery() {
    ListDeviceLocationsInput expected =
        ListDeviceLocationsInput.builder()
            .deviceId(ID)
            .startTime(Instant.parse("2026-12-30T00:00:00Z"))
            .endTime(Instant.parse("2026-12-31T00:00:00Z"))
            .nextToken("t")
            .maxResults(50)
            .build();
    when(locations.list(expected))
        .thenReturn(ListDeviceLocationsOutput.builder().locations(List.of()).build());

    RestJson.Response got =
        call(
            "GET",
            BASE + "/locations",
            "",
            Map.of(
                "startTime", "2026-12-29T16:00:00-08:00",
                "endTime", "2026-12-31T00:00:00Z",
                "nextToken", "t",
                "maxResults", "50"));
    assertEquals(200, got.status(), got.body());
    assertEquals("{\"locations\":[]}", got.body());
    assertTrue(audit.getLast().contains("\"operation\":\"ListDeviceLocations\""), audit.getLast());
  }

  @Test
  void refusesBadLocationQueries() {
    for (Map<String, String> query :
        List.of(
            Map.of("startTime", "yesterday"),
            Map.of("endTime", "2026-12-31"),
            Map.of("maxResults", "0"),
            Map.of("maxResults", "501"),
            Map.of("maxResults", "many"))) {
      assertEquals(400, call("GET", BASE + "/locations", "", query).status(), query.toString());
    }
    verify(locations, never()).list(any());

    when(locations.list(any()))
        .thenThrow(DeviceNotFound.builder().message("No device " + ID + ".").build());
    RestJson.Response missing = call("GET", BASE + "/locations", "");
    assertEquals(404, missing.status());
    assertEquals("DeviceNotFound", missing.headers().get("X-Amzn-Errortype"));
  }

  @Test
  void refusesBadMetricsQueries() {
    for (Map<String, String> query :
        List.of(
            Map.of("afterSeq", "x"),
            Map.of("afterSeq", "-1"),
            Map.of("windows", "yes"),
            Map.of("step", "2h"),
            Map.of("sessionId", "lowercase"),
            Map.of("maxResults", "501"))) {
      assertEquals(
          400, call("GET", BASE + "/streams/pocket/metrics", "", query).status(), query.toString());
    }
    assertEquals(
        400,
        call("GET", BASE + "/streams/pocket/sessions", "", Map.of("maxResults", "101")).status());
    verify(metrics, never()).get(any());
    verify(metrics, never()).list(any());

    when(metrics.get(any()))
        .thenThrow(StreamSessionNotFound.builder().message("No sessions.").build());
    RestJson.Response missing = call("GET", BASE + "/streams/pocket/metrics", "");
    assertEquals(404, missing.status());
    assertEquals("StreamSessionNotFound", missing.headers().get("X-Amzn-Errortype"));
  }

  @Test
  void answersReadsWith200() {
    RestJson.Response streams = call("GET", BASE + "/streams", "");
    assertEquals(200, streams.status());
    assertTrue(streams.body().contains("\"streamId\":\"pocket\""), streams.body());
    assertEquals(200, call("GET", BASE, "").status());
    assertEquals(200, call("GET", BASE + "/inputs", "").status());
    assertEquals(200, call("GET", BASE + "/profiles", "").status());
    assertEquals(200, call("GET", BASE + "/streams/pocket", "").status());
    assertEquals(200, call("GET", "/v1/control/devices", "", Map.of("maxResults", "2")).status());
  }

  @Test
  void answersStreamStatusFromTheDevice() {
    commands.answer(StreamCommandsTest.succeeded(StreamCommandsTest.STATUS_NOW));
    RestJson.Response status = call("GET", BASE + "/streams/pocket/status", "");
    assertEquals(200, status.status(), status.body());
    assertTrue(status.body().contains("\"log\":[\"SRT connected\""), status.body());
    assertTrue(status.body().contains("\"bitrateKbps\":2800"), status.body());
    assertTrue(audit.getLast().contains("\"operation\":\"GetStreamStatus\""), audit.getLast());
    assertTrue(audit.getLast().contains("\"result\":\"ok\""), audit.getLast());
    assertEquals(404, call("GET", BASE + "/streams/nope/status", "").status());
  }

  @Test
  void readsTheLocationWithoutAuditingIt() {
    assertEquals(409, call("GET", BASE + "/location", "").status(), "no gps shadow yet");
    assertTrue(audit.getLast().contains("\"result\":\"DeviceStateUnavailable\""), audit.getLast());
    shadows.documents.put(
        DeviceDirectoryTest.THING + "/gps", StreamShadowTest.fixture("gps-shadow-fix.json"));
    when(locations.networkLocation(ID))
        .thenReturn(
            Optional.of(
                NetworkLocation.builder()
                    .result(NetworkLocationResult.NOT_FOUND)
                    .scannedAt(Instant.parse("2027-01-01T20:00:00Z"))
                    .wifiAccessPoints(12)
                    .bluetoothBeacons(3)
                    .provider("beacondb")
                    .build()));
    RestJson.Response location = call("GET", BASE + "/location", "");
    assertEquals(200, location.status());
    for (String field :
        List.of(
            "\"networkLocation\":{\"result\":\"not_found\"",
            "\"gpsd\":\"connected\"",
            "\"mode\":\"3d\"",
            "\"latitude\":12.345678",
            "\"longitude\":-98.765432",
            "\"reportedAt\":")) {
      assertTrue(location.body().contains(field), field + " in " + location.body());
    }
    String line = audit.getLast();
    assertTrue(line.contains("\"operation\":\"GetDeviceLocation\""), line);
    assertTrue(line.contains("\"result\":\"ok\""), line);
    assertFalse(line.contains("12.34") || line.contains("98.76"), "no position in " + line);
    assertTrue(errors.isEmpty(), errors.toString());
  }

  @Test
  void readsUplinksWithPublicAddressesOnlyWhenAsked() {
    assertEquals(409, call("GET", BASE + "/uplinks", "").status(), "no net shadow yet");
    shadows.documents.put(
        DeviceDirectoryTest.THING + "/net", StreamShadowTest.fixture("net-shadow-uplinks.json"));
    shadows.documents.put(
        DeviceDirectoryTest.THING + "/stream", StreamShadowTest.fixture("stream-shadow-bond.json"));

    RestJson.Response plain = call("GET", BASE + "/uplinks", "");
    assertEquals(200, plain.status());
    for (String field :
        List.of(
            "\"interface\":\"wlP2p33s0\"",
            "\"sharesPublicAddressWith\":[\"enP4p65s0\"]",
            "\"state\":\"standby\"",
            "\"reportedAt\":")) {
      assertTrue(plain.body().contains(field), field + " in " + plain.body());
    }
    assertFalse(plain.body().contains("203.0.113"), "no public address: " + plain.body());

    RestJson.Response full =
        call("GET", BASE + "/uplinks", "", Map.of("includePublicAddresses", "true"));
    assertEquals(200, full.status());
    assertTrue(full.body().contains("\"address\":\"203.0.113.7\""), full.body());
    assertFalse(
        call("GET", BASE + "/uplinks", "", Map.of("includePublicAddresses", "false"))
            .body()
            .contains("203.0.113"));
    assertEquals(
        400, call("GET", BASE + "/uplinks", "", Map.of("includePublicAddresses", "yes")).status());

    for (String line : audit) {
      assertFalse(line.contains("203.0.113.7") || line.contains("198.51.100.9"), line);
    }
    assertTrue(audit.getLast().contains("\"operation\":\"GetDeviceUplinks\""), audit.getLast());
    assertTrue(errors.isEmpty(), errors.toString());
  }

  @Test
  void answersChangesWith202AndAudits() throws java.security.GeneralSecurityException {
    StreamCommandsTest.reportKey(shadows, StreamCommandsTest.keyPair());
    for (int i = 0; i < 4; i++) {
      commands.answer(StreamCommandsTest.succeeded(StreamCommandsTest.STATUS));
    }
    assertEquals(202, call("POST", BASE + "/streams/pocket/start", "").status());
    assertEquals(
        202, call("POST", BASE + "/streams/pocket/stop", "{\"clientToken\":\"t-1\"}").status());
    assertEquals(202, call("PATCH", BASE + "/streams/pocket", "{\"profile\":\"hevc\"}").status());
    RestJson.Response destination =
        call(
            "PUT",
            BASE + "/streams/pocket/destination",
            "{\"url\":\"srt://other.example.com:4001?latency=1000\"}");
    assertEquals(202, destination.status());
    assertTrue(destination.body().contains("\"previous\""), destination.body());
    String line = audit.getLast();
    assertTrue(line.startsWith("{\"type\":\"control-audit\""), line);
    for (String field :
        List.of(
            "\"time\":\"2026-11-21T23:00:00Z\"",
            "\"requestId\":\"req-1\"",
            "\"operation\":\"SetStreamDestination\"",
            "\"caller\":\"" + CALLER + "\"",
            "\"sourceIp\":\"198.51.100.7\"",
            "\"deviceId\":\"" + ID + "\"",
            "\"streamId\":\"pocket\"",
            "\"destination\":\"srt://other.example.com:4001?latency=1000\"",
            "\"result\":\"ok\"")) {
      assertTrue(line.contains(field), field + " in " + line);
    }
  }

  @Test
  void validatesInputsAndReportsModelledErrors() {
    RestJson.Response badId = call("GET", "/v1/control/devices/not-a-device", "");
    assertEquals(400, badId.status());
    assertEquals("ValidationException", badId.headers().get("X-Amzn-Errortype"));
    assertEquals(
        400, call("GET", "/v1/control/devices", "", Map.of("maxResults", "lots")).status());
    assertEquals(400, call("GET", "/v1/control/devices", "", Map.of("maxResults", "0")).status());
    assertEquals(400, call("PATCH", BASE + "/streams/pocket", "{not json").status());
    assertEquals(
        400,
        call("PATCH", BASE + "/streams/pocket", "{\"bitrate\":{\"overrideKbps\":5}}").status());

    RestJson.Response invalid =
        call("PUT", BASE + "/streams/pocket/destination", "{\"url\":\"srt://h:1?mode=listener\"}");
    assertEquals(400, invalid.status());
    assertEquals("InvalidDestination", invalid.headers().get("X-Amzn-Errortype"));
    assertTrue(invalid.body().contains("\"part\":\"mode\""), invalid.body());
    assertTrue(audit.getLast().contains("\"result\":\"InvalidDestination\""));

    // A destination's SRT passphrase never reaches the audit log, valid URL or not.
    call(
        "PUT",
        BASE + "/streams/pocket/destination",
        "{\"url\":\"srt://h:1?passphrase=correct-horse-9\"}");
    assertTrue(audit.getLast().contains("passphrase=***"), audit.getLast());
    call(
        "PUT",
        BASE + "/streams/pocket/destination",
        "{\"url\":\"srt://h:1?mode=x&passphrase=correct-horse-9\"}");
    assertFalse(String.join("\n", audit).contains("correct-horse-9"));

    RestJson.Response missing = call("GET", BASE + "/streams/nope", "");
    assertEquals(404, missing.status());
    assertEquals("StreamNotFound", missing.headers().get("X-Amzn-Errortype"));
  }

  @Test
  void hidesUnexpectedFailures() {
    Shadows broken =
        new Shadows() {
          @Override
          public Optional<byte[]> get(String thingName, String name) {
            throw new IllegalStateException("throttled");
          }
        };
    api = api(ControlServiceTest.service(devices, broken, commands, settings));
    RestJson.Response response = call("GET", BASE + "/streams", "");
    assertEquals(500, response.status());
    assertEquals("InternalError", response.headers().get("X-Amzn-Errortype"));
    assertFalse(response.body().contains("throttled"), "no detail in the body");
    assertTrue(errors.getLast().contains("throttled"), "but in the log");
    assertTrue(audit.getLast().contains("\"result\":\"InternalError\""));
  }

  @Test
  void namesDevicesAndAuditsTheName() {
    DeviceSummary named =
        DeviceSummary.builder()
            .deviceId(ID)
            .thingName(DeviceDirectoryTest.THING)
            .name("Orange Pi / backpack")
            .role(DeviceRole.TRANSCODER)
            .status(DeviceStatus.ACTIVE)
            .build();
    when(devices.rename(ID, "Orange Pi / backpack")).thenReturn(Optional.of(named));
    RestJson.Response set = call("PUT", BASE + "/name", "{\"name\": \"Orange Pi / backpack\"}");
    assertEquals(200, set.status(), set.body());
    assertTrue(set.body().contains("\"name\":\"Orange Pi / backpack\""), set.body());
    assertTrue(audit.getLast().contains("\"operation\":\"SetDeviceName\""), audit.getLast());
    assertTrue(audit.getLast().contains("\"name\":\"Orange Pi / backpack\""), audit.getLast());

    when(devices.rename(ID, null)).thenReturn(Optional.of(named.toBuilder().name(null).build()));
    RestJson.Response removed = call("DELETE", BASE + "/name", "");
    assertEquals(200, removed.status(), removed.body());
    assertFalse(removed.body().contains("\"name\""), removed.body());
    assertTrue(audit.getLast().contains("\"operation\":\"DeleteDeviceName\""));
    assertTrue(audit.getLast().contains("\"result\":\"ok\""));

    when(devices.rename(ID, "Gone")).thenReturn(Optional.empty());
    assertEquals(404, call("PUT", BASE + "/name", "{\"name\": \"Gone\"}").status());
    assertTrue(audit.getLast().contains("\"result\":\"DeviceNotFound\""), audit.getLast());

    for (String bad :
        new String[] {
          "\" lead\"", "\"trail \"", "\"\"", "\"a\\nb\"", "\"" + "x".repeat(65) + "\""
        }) {
      RestJson.Response refused = call("PUT", BASE + "/name", "{\"name\": " + bad + "}");
      assertEquals(400, refused.status(), bad + ": " + refused.body());
    }
    assertEquals(400, call("PUT", BASE + "/name", "{}").status(), "name is required");
  }

  @Test
  void setsAndRemovesWifiNetworksAndAuditsTheSsidOnly() {
    commands.answer(
        new Commands.Execution(
            "SUCCEEDED",
            null,
            null,
            "{\"network\":{\"ssid\":\"Cafe\",\"security\":\"open\",\"hidden\":false}}"));
    RestJson.Response set = call("PUT", BASE + "/wifi/networks", "{\"ssid\": \"Cafe\"}");
    assertEquals(200, set.status(), set.body());
    assertTrue(set.body().contains("\"security\":\"open\""), set.body());
    assertTrue(audit.getLast().contains("\"ssid\":\"Cafe\""), audit.getLast());
    assertTrue(audit.getLast().contains("\"operation\":\"SetWifiNetwork\""));

    // A passphrase without the device's key: refused, and never in the audit log.
    RestJson.Response refused =
        call(
            "PUT",
            BASE + "/wifi/networks",
            "{\"ssid\": \"Home\", \"passphrase\": \"correct horse battery\"}");
    assertEquals(409, refused.status(), refused.body());
    assertTrue(refused.body().contains("no_secrets_key"), refused.body());
    assertFalse(String.join("\n", audit).contains("horse"));
    assertFalse(String.join("\n", errors).contains("horse"));

    commands.answer(new Commands.Execution("SUCCEEDED", null, null, "{\"removed\":true}"));
    RestJson.Response removed =
        call("DELETE", BASE + "/wifi/networks", "", Map.of("ssid", "Venue / Media"));
    assertEquals(200, removed.status(), removed.body());
    assertTrue(removed.body().contains("\"removed\":true"));
    assertTrue(audit.getLast().contains("\"ssid\":\"Venue / Media\""), audit.getLast());

    assertEquals(400, call("DELETE", BASE + "/wifi/networks", "").status(), "ssid is required");
    assertEquals(409, call("GET", BASE + "/wifi/networks", "").status(), "no net shadow");
    RestJson.Response weak =
        call("PUT", BASE + "/wifi/networks", "{\"ssid\": \"Home\", \"passphrase\": \"short\"}");
    assertEquals(400, weak.status(), "the model's rules: " + weak.body());
  }

  @Test
  void routesTheCameraOperationsWithTheirParameters() {
    String camera = BASE + "/cameras/stage-left";
    assertEquals(
        "ListCameras", ControlApi.route("GET", BASE + "/cameras").orElseThrow().operation());
    for (String[] route :
        new String[][] {
          {"PUT", camera, "PutCamera"},
          {"DELETE", camera, "DeleteCamera"},
          {"POST", camera + "/home", "HomeCamera"},
          {"POST", camera + "/presets/3/recall", "RecallCameraPreset"},
          {"POST", camera + "/presets/3/save", "SaveCameraPreset"}
        }) {
      ControlApi.Route found = ControlApi.route(route[0], route[1]).orElseThrow();
      assertEquals(route[2], found.operation());
      assertEquals(ID, found.deviceId());
      assertEquals("stage-left", found.cameraId());
      assertEquals(null, found.streamId());
    }
    assertEquals(
        "3", ControlApi.route("POST", camera + "/presets/3/recall").orElseThrow().preset());
    assertTrue(ControlApi.route("GET", camera).isEmpty(), "ListCameras has them");
    assertTrue(ControlApi.route("GET", camera + "/presets/3/recall").isEmpty());
  }

  @Test
  void recallsPresetAndAuditsTheCameraAndPreset() {
    commands.answer(
        new Commands.Execution(
            "SUCCEEDED", null, null, "{\"accepted\":true,\"at\":\"2026-12-21T07:00:00.120Z\"}"));
    RestJson.Response recalled = call("POST", BASE + "/cameras/stage-left/presets/3/recall", "");
    assertEquals(200, recalled.status(), recalled.body());
    assertTrue(recalled.body().contains("\"at\":\"2026-12-21T07:00:00.12Z\""), recalled.body());
    assertEquals(CameraControl.RECALL_COMMAND, commands.started.getLast().command());
    assertEquals(
        Map.of("camera_id", "stage-left", "preset", 3),
        Map.of(
            "camera_id",
            ShadowJson.string(commands.args(), "camera_id").orElseThrow(),
            "preset",
            ShadowJson.integer(commands.args(), "preset").orElseThrow()));
    assertTrue(audit.getLast().contains("\"operation\":\"RecallCameraPreset\""), audit.getLast());
    assertTrue(audit.getLast().contains("\"cameraId\":\"stage-left\""), audit.getLast());
    assertTrue(audit.getLast().contains("\"preset\":\"3\""), audit.getLast());
  }

  @Test
  void refusesPresetOutsideZeroTo255WithoutSendingIt() {
    for (String preset : new String[] {"256", "-1", "x", "1e2", "+3", "0003"}) {
      RestJson.Response refused =
          call("POST", BASE + "/cameras/stage-left/presets/" + preset + "/recall", "");
      assertEquals(400, refused.status(), preset + ": " + refused.body());
    }
    assertTrue(commands.started.isEmpty(), "nothing was sent");
  }

  @Test
  void refusesCameraIdOrAddressOutsideTheContractWithoutSendingIt() {
    assertEquals(
        400, call("PUT", BASE + "/cameras/Stage", "{\"address\":\"192.168.5.40\"}").status());
    assertEquals(
        400, call("PUT", BASE + "/cameras/stage", "{\"address\":\"birddog.local\"}").status());
    assertEquals(
        400,
        call("PUT", BASE + "/cameras/stage", "{\"address\":\"192.168.5.40\",\"port\":0}").status());
    assertTrue(commands.started.isEmpty(), "nothing was sent");
  }

  @Test
  void rebootsAndPowersOffAndAuditsForce() {
    commands.answer(
        new Commands.Execution(
            "SUCCEEDED",
            null,
            null,
            "{\"accepted\":true,\"at\":\"2026-12-16T16:00:05.000Z\",\"action\":\"reboot\"}"));
    RestJson.Response reboot = call("POST", BASE + "/reboot", "");
    assertEquals(202, reboot.status(), reboot.body());
    assertTrue(reboot.body().contains("\"action\":\"reboot\""), reboot.body());
    assertTrue(audit.getLast().contains("\"operation\":\"RebootDevice\""), audit.getLast());
    assertTrue(audit.getLast().contains("\"force\":false"), audit.getLast());
    assertEquals(PowerControl.REBOOT_COMMAND, commands.started.getLast().command());

    commands.answer(
        new Commands.Execution(
            "SUCCEEDED", null, null, "{\"accepted\":false,\"live_streams\":[\"pocket\"]}"));
    RestJson.Response refused = call("POST", BASE + "/power-off", "{\"force\": false}");
    assertEquals(409, refused.status(), refused.body());
    assertTrue(refused.body().contains("streams_live"), refused.body());
    assertTrue(refused.body().contains("\"pocket\""), refused.body());
    assertTrue(audit.getLast().contains("\"result\":\"DevicePowerRefused\""), audit.getLast());

    commands.answer(
        new Commands.Execution(
            "SUCCEEDED",
            null,
            null,
            "{\"accepted\":true,\"at\":\"2026-12-16T16:00:05Z\",\"action\":\"poweroff\"}"));
    RestJson.Response off = call("POST", BASE + "/power-off", "{\"force\": true}");
    assertEquals(202, off.status(), off.body());
    assertTrue(off.body().contains("\"action\":\"poweroff\""), off.body());
    assertTrue(audit.getLast().contains("\"force\":true"), audit.getLast());
    assertEquals(PowerControl.POWEROFF_COMMAND, commands.started.getLast().command());

    assertEquals(400, call("POST", BASE + "/reboot", "{\"force\": \"yes\"}").status());
  }
}
