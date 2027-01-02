package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.core.serde.document.Document;
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.DeviceRole;
import tv.kenley.helios.cloud.control.model.DeviceStateUnavailable;
import tv.kenley.helios.cloud.control.model.DeviceStatus;
import tv.kenley.helios.cloud.control.model.DeviceSummary;
import tv.kenley.helios.cloud.control.model.Hotspot;
import tv.kenley.helios.cloud.control.model.HotspotCredential;
import tv.kenley.helios.cloud.control.model.HotspotRefused;
import tv.kenley.helios.cloud.control.model.HotspotSecurity;
import tv.kenley.helios.cloud.control.model.HotspotVendor;
import tv.kenley.helios.cloud.control.model.SetHotspotInput;

class HotspotControlTest {
  static final String ID = DeviceDirectoryTest.ID;
  static final String THING = DeviceDirectoryTest.THING;

  private ControlServiceTest.FakeShadows shadows;
  private WifiControlTest.FakeCommands commands;
  private WifiControlTest.Moving clock;
  private int pauses;
  private HotspotControl hotspots;
  private KeyPair device;

  @BeforeEach
  void setUp() throws GeneralSecurityException {
    shadows = new ControlServiceTest.FakeShadows();
    commands = new WifiControlTest.FakeCommands();
    clock = new WifiControlTest.Moving();
    DeviceDirectory devices = mock(DeviceDirectory.class);
    when(devices.get(ID))
        .thenReturn(
            Optional.of(
                DeviceSummary.builder()
                    .deviceId(ID)
                    .thingName(THING)
                    .role(DeviceRole.TRANSCODER)
                    .status(DeviceStatus.ACTIVE)
                    .build()));
    hotspots =
        new HotspotControl(
            devices,
            shadows,
            commands,
            clock,
            duration -> {
              pauses++;
              clock.now = clock.now.plus(duration);
            });
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp256r1"));
    device = generator.generateKeyPair();
  }

  private byte[] devicePoint() {
    ECPublicKey key = (ECPublicKey) device.getPublic();
    byte[] out = new byte[65];
    out[0] = 0x04;
    byte[] x = key.getW().getAffineX().toByteArray();
    byte[] y = key.getW().getAffineY().toByteArray();
    System.arraycopy(
        x,
        Math.max(0, x.length - 32),
        out,
        1 + 32 - Math.min(32, x.length),
        Math.min(32, x.length));
    System.arraycopy(
        y,
        Math.max(0, y.length - 32),
        out,
        33 + 32 - Math.min(32, y.length),
        Math.min(32, y.length));
    return out;
  }

  private void reportSecretsKey(String suite) {
    String key = Base64.getUrlEncoder().withoutPadding().encodeToString(devicePoint());
    shadows.documents.put(
        THING + "/helios",
        ("{\"state\":{\"reported\":{\"secrets_key\":{\"suite\":\""
                + suite
                + "\",\"public\":\""
                + key
                + "\"}}}}")
            .getBytes(StandardCharsets.UTF_8));
  }

  private static Commands.Execution succeeded(String result) {
    return new Commands.Execution("SUCCEEDED", null, null, result);
  }

  private static SetHotspotInput input(String name, String username, String secret) {
    SetHotspotInput.Builder input =
        SetHotspotInput.builder()
            .deviceId(ID)
            .name(name)
            .vendor(HotspotVendor.GLINET)
            .interfaceMember("eth1");
    if (secret != null) {
      HotspotCredential.Builder credential = HotspotCredential.builder().secret(secret);
      if (username != null) {
        credential.username(username);
      }
      input.credential(credential.build());
    }
    return input.build();
  }

  @Test
  void listsTheHotspotsTheDeviceReportsInCamelCase() {
    shadows.documents.put(
        THING + "/net",
        """
        {"state": {"reported": {"hotspots": [
          {"name": "home", "vendor": "glinet", "interface": "eth1", "port": 80,
           "security": "password", "address": "192.168.8.1", "operator": "Example",
           "technology": "5G", "roaming": false, "cell_id": "1110F4016", "plmn": "310-260",
           "bands": ["n25", "n41"], "nr5g": {"rsrp_dbm": -99, "rsrq_db": -11, "sinr_db": 12},
           "lte": {"rssi_dbm": -67}},
          {"name": "garage", "vendor": "netgear", "interface": "eth3", "port": 80,
           "security": "password", "error": "interface eth3 is not present"},
          {"name": "bad", "vendor": "acme", "interface": "eth5", "port": 80, "security": "none"},
          {"vendor": "netgear", "interface": "eth4", "port": 80, "security": "none"}
        ]}}}
        """
            .getBytes(StandardCharsets.UTF_8));
    var listed = hotspots.list(ID);
    assertNull(listed.isConnected(), "the device's connection isn't known");
    List<Hotspot> all = listed.getHotspots();
    assertEquals(2, all.size(), "the unknown-vendor and nameless entries are dropped");
    Hotspot home = all.get(0);
    assertEquals("home", home.getName());
    assertEquals(HotspotVendor.GLINET, home.getVendor());
    assertEquals("eth1", home.getInterface());
    assertEquals(80, home.getPort());
    assertEquals(HotspotSecurity.PASSWORD, home.getSecurity());
    assertEquals("1110F4016", home.getCellId());
    assertEquals("310-260", home.getPlmn());
    assertEquals(List.of("n25", "n41"), home.getBands());
    assertEquals(false, home.isRoaming());
    assertEquals(-99, home.getNr5g().getRsrpDbm());
    assertEquals(-11, home.getNr5g().getRsrqDb());
    assertEquals(12, home.getNr5g().getSinrDb());
    assertEquals(-67, home.getLte().getRssiDbm());
    assertNull(home.getLte().getRsrpDbm(), "absent metrics stay absent");
    assertEquals("interface eth3 is not present", all.get(1).getError());

    shadows.documents.put(THING + "/net", "{\"state\":{\"reported\":{}}}".getBytes());
    assertThrows(DeviceStateUnavailable.class, () -> hotspots.list(ID), "no hotspots reported");
    shadows.documents.remove(THING + "/net");
    assertThrows(DeviceStateUnavailable.class, () -> hotspots.list(ID), "no net shadow");
    assertThrows(DeviceNotFound.class, () -> hotspots.list("d-unknown"));
  }

  @Test
  void sealsTheCredentialToTheDeviceForThisHotspot() throws Exception {
    reportSecretsKey(Sealing.SUITE);
    commands.answer(
        new Commands.Execution("CREATED", null, null, null),
        new Commands.Execution("IN_PROGRESS", null, null, null),
        succeeded(
            "{\"hotspot\":{\"name\":\"home\",\"vendor\":\"glinet\",\"interface\":\"eth1\","
                + "\"port\":80,\"security\":\"password\"}}"));

    Hotspot hotspot = hotspots.set(input("home", "root", "opensesame")).getHotspot();

    assertEquals("home", hotspot.getName());
    assertEquals(HotspotSecurity.PASSWORD, hotspot.getSecurity());
    assertEquals(2, pauses, "polled until it finished");
    WifiControlTest.FakeCommands.Started started = commands.started.getLast();
    assertEquals(THING, started.thing());
    assertEquals(HotspotControl.SET_COMMAND, started.command());
    String json = new String(Base64.getDecoder().decode(started.args()), StandardCharsets.UTF_8);
    assertFalse(json.contains("opensesame"), "never sent in clear: " + json);

    Document args = commands.args();
    assertEquals("home", ShadowJson.string(args, "name").orElseThrow());
    assertEquals("glinet", ShadowJson.string(args, "vendor").orElseThrow());
    assertEquals("eth1", ShadowJson.string(args, "interface").orElseThrow());
    assertEquals("root", ShadowJson.string(args, "credential", "username").orElseThrow());
    Sealing.Sealed sealed =
        new Sealing.Sealed(
            ShadowJson.string(args, "credential", "sealed", "enc").orElseThrow(),
            ShadowJson.string(args, "credential", "sealed", "ct").orElseThrow());
    byte[] opened =
        Sealing.open(
            device.getPrivate(),
            devicePoint(),
            sealed,
            Sealing.info(THING),
            "net.cellular.credential home".getBytes(StandardCharsets.UTF_8));
    assertEquals("opensesame", new String(opened, StandardCharsets.UTF_8));
    assertThrows(
        GeneralSecurityException.class,
        () ->
            Sealing.open(
                device.getPrivate(),
                devicePoint(),
                sealed,
                Sealing.info(THING),
                "net.cellular.credential van".getBytes(StandardCharsets.UTF_8)),
        "bound to its name");
  }

  @Test
  void hotspotWithoutCredentialCarriesHostAndPort() {
    commands.answer(
        succeeded(
            "{\"hotspot\":{\"name\":\"home\",\"vendor\":\"glinet\",\"interface\":\"eth1\","
                + "\"port\":8080,\"security\":\"none\",\"host\":\"192.168.100.1\"}}"));
    Hotspot hotspot =
        hotspots
            .set(
                SetHotspotInput.builder()
                    .deviceId(ID)
                    .name("home")
                    .vendor(HotspotVendor.FUJISOFT)
                    .interfaceMember("eth1")
                    .host("192.168.100.1")
                    .port(8080)
                    .build())
            .getHotspot();
    assertEquals(HotspotSecurity.NONE, hotspot.getSecurity());
    assertEquals("192.168.100.1", hotspot.getHost());
    assertTrue(ShadowJson.at(commands.args(), "credential").isEmpty(), "no credential");
    assertEquals("fujisoft", ShadowJson.string(commands.args(), "vendor").orElseThrow());
    assertEquals("192.168.100.1", ShadowJson.string(commands.args(), "host").orElseThrow());
    assertEquals(8080, ShadowJson.integer(commands.args(), "port").orElseThrow());
  }

  @Test
  void credentialsNeedTheDevicesKey() {
    HotspotRefused none =
        assertThrows(HotspotRefused.class, () -> hotspots.set(input("home", null, "secret")));
    assertEquals("no_secrets_key", none.getReason());
    reportSecretsKey("hpke-x25519");
    assertEquals(
        "no_secrets_key",
        assertThrows(HotspotRefused.class, () -> hotspots.set(input("home", null, "secret")))
            .getReason());
    shadows.documents.put(
        THING + "/helios",
        ("{\"state\":{\"reported\":{\"secrets_key\":{\"suite\":\"" + Sealing.SUITE + "\"}}}}")
            .getBytes(StandardCharsets.UTF_8));
    assertEquals(
        "no_secrets_key",
        assertThrows(HotspotRefused.class, () -> hotspots.set(input("home", null, "secret")))
            .getReason());
    assertTrue(commands.started.isEmpty(), "nothing sent");
  }

  @Test
  void passesTheDevicesRefusalsOn() {
    for (String[] row :
        new String[][] {
          {"FAILED", "INVALID_NAME", "invalid_name"},
          {"FAILED", "INVALID_INTERFACE", "invalid_interface"},
          {"FAILED", "INVALID_HOST", "invalid_host"},
          {"FAILED", "INVALID_PORT", "invalid_port"},
          {"FAILED", "TOO_MANY", "too_many"},
          {"FAILED", "SECRET_UNREADABLE", "secret_unreadable"},
          {"REJECTED", "UNKNOWN_COMMAND", "unsupported"},
          {"FAILED", "MODULE_UNAVAILABLE", "apply_failed"},
          {"FAILED", "INTERNAL", "apply_failed"},
          {"FAILED", null, "apply_failed"},
        }) {
      commands.answer(new Commands.Execution(row[0], row[1], row[1] == null ? null : "why", null));
      HotspotRefused refused =
          assertThrows(HotspotRefused.class, () -> hotspots.delete(ID, "home"), row[1]);
      assertEquals(row[2], refused.getReason());
    }
  }

  @Test
  void removesHotspots() {
    commands.answer(succeeded("{\"removed\":true}"));
    assertTrue(hotspots.delete(ID, "van roof").isRemoved());
    assertEquals(HotspotControl.REMOVE_COMMAND, commands.started.getLast().command());
    assertEquals("van roof", ShadowJson.string(commands.args(), "name").orElseThrow());
    commands.answer(succeeded(null));
    assertFalse(hotspots.delete(ID, "home").isRemoved(), "no result: not removed");
  }

  @Test
  void anAnswerWithoutTheHotspotIsAnError() {
    commands.answer(succeeded("{}"));
    assertThrows(IllegalStateException.class, () -> hotspots.set(input("home", null, null)));
  }
}
