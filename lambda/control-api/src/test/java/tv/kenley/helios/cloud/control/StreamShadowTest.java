package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tv.kenley.helios.cloud.control.model.BitrateMode;
import tv.kenley.helios.cloud.control.model.BitrateSetting;
import tv.kenley.helios.cloud.control.model.CameraInput;
import tv.kenley.helios.cloud.control.model.CameraSource;
import tv.kenley.helios.cloud.control.model.DesiredState;
import tv.kenley.helios.cloud.control.model.Input;
import tv.kenley.helios.cloud.control.model.ProfileDescription;
import tv.kenley.helios.cloud.control.model.RtmpIngestInput;
import tv.kenley.helios.cloud.control.model.RtmpSource;
import tv.kenley.helios.cloud.control.model.Source;
import tv.kenley.helios.cloud.control.model.StreamDescription;
import tv.kenley.helios.cloud.control.model.StreamState;
import tv.kenley.helios.cloud.control.model.TestSource;

class StreamShadowTest {
  static final String POCKET_URL =
      "srt://ingest.example.com:4001?streamid=publish/live/pocket&latency=2000";

  static byte[] fixture(String name) {
    try (InputStream in = StreamShadowTest.class.getResourceAsStream("/" + name)) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  static StreamShadow shadow(String name) {
    return new StreamShadow(ShadowJson.parse(fixture(name)));
  }

  private static Source rtmp(String key) {
    return Source.builder().rtmp(RtmpSource.builder().key(key).build()).build();
  }

  private static Source camera(String video, String audio) {
    CameraSource.Builder camera = CameraSource.builder().video(video);
    if (audio != null) {
      camera.audio(audio);
    }
    return Source.builder().camera(camera.build()).build();
  }

  @Test
  void currentDaemonsStreamHasNoReportedBlockButStartsAndStops() {
    StreamShadow s = shadow("stream-shadow-current.json");
    assertTrue(s.reported());
    assertEquals(41, s.version());
    assertEquals(List.of("pocket"), s.streamIds());
    StreamDescription pocket = s.commanded("pocket", Map.of(), Optional.empty());
    assertEquals(DesiredState.LIVE, pocket.getDesired().getState(), "the device's own");
    assertNull(pocket.getReported(), "no destination reported yet");
    assertFalse(pocket.isPending());
    assertFalse(s.reportsInputs());
    assertFalse(s.reportsProfiles());
    assertTrue(s.offers(rtmp("ingest-9")), "no inputs reported: the device decides");
    assertTrue(s.hasProfile("anything"));
    assertEquals(Optional.empty(), s.reportedDestination("pocket"));
  }

  @Test
  void showsWhatWasSetBesideTheReportedState() {
    StreamShadow s = shadow("stream-shadow-control.json");
    assertEquals(42, s.version());
    assertEquals(List.of("backpack", "pattern", "pocket"), s.streamIds());
    Map<String, Object> set = new java.util.LinkedHashMap<>();
    set.put("state", "live");
    set.put("source", Map.of("type", "rtmp", "camera", 1));
    set.put("profile", "hevc-720p");
    set.put("destination", POCKET_URL);
    set.put("bitrate_kbps", 3000);
    set.put("source_ceiling_percent", 70);
    StreamDescription pocket = s.commanded("pocket", set, Optional.empty());
    assertEquals(DesiredState.LIVE, pocket.getDesired().getState());
    assertEquals(rtmp("ingest-1"), pocket.getDesired().getSource());
    assertEquals("hevc-720p", pocket.getDesired().getProfile());
    assertEquals(POCKET_URL, pocket.getDesired().getDestination());
    assertEquals(
        BitrateSetting.builder().overrideKbps(3000).build(), pocket.getDesired().getBitrate());
    assertEquals(70, pocket.getDesired().getSourceCeilingPercent());

    var reported = pocket.getReported();
    assertEquals(StreamState.LIVE, reported.getState());
    assertEquals(Instant.parse("2026-11-21T22:40:00Z"), reported.getSince());
    assertEquals(rtmp("ingest-1"), reported.getSource());
    assertEquals("hevc", reported.getProfile());
    assertEquals(POCKET_URL, reported.getDestination());
    assertEquals(3000, reported.getBitrateKbps());
    assertEquals(3000, reported.getBitrateOverrideKbps());
    assertEquals(2668, reported.getBitrateCeilingKbps());
    assertEquals(3812, reported.getSourceKbps());
    assertEquals(1, reported.getActiveLinks());
    assertEquals(29.97f, reported.getEncoder().getFps());
    assertEquals(2L, reported.getEncoder().getDupFrames());

    assertTrue(
        pocket.getRejected() == null || pocket.getRejected().isEmpty(),
        "a command answers refusals itself: the shadow's rejected isn't shown");
    assertFalse(pocket.isPending(), "never, with commands");
    assertEquals(Optional.of(POCKET_URL), s.reportedDestination("pocket"));

    StreamDescription backpack =
        s.commanded("backpack", Map.of("bitrate_kbps", ShadowJson.NULL), Optional.empty());
    assertEquals(DesiredState.STOPPED, backpack.getDesired().getState(), "the device's own");
    assertInstanceOf(BitrateSetting.ProfileDefaultMember.class, backpack.getDesired().getBitrate());
    assertEquals(camera("0bda:5830:CAM1", "0bda:5830:CAM1"), backpack.getReported().getSource());
    assertEquals(2, backpack.getReported().getActiveLinks());
    assertFalse(backpack.isPending());

    StreamDescription pattern = s.commanded("pattern", Map.of(), Optional.empty());
    assertNull(pattern.getReported(), "no destination or bitrate reported");
    assertEquals(DesiredState.LIVE, pattern.getDesired().getState(), "the device's own");
    assertFalse(pattern.isPending());
    assertTrue(pattern.getRejected() == null || pattern.getRejected().isEmpty());
  }

  private static StreamShadow reporting(String streams) {
    return new StreamShadow(
        ShadowJson.parse(
            ("{\"version\":7,\"state\":{\"reported\":{\"streams\":" + streams + "}}}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
  }

  /** A stream block as a Helios since 0.4.0 reports it, with these overrides. */
  private static String block(String desired, String bitrateOverride, String overrides) {
    return "{\"state\":\"waiting_for_input\",\"since\":\"2026-12-19T18:33:51Z\","
        + "\"desired\":\""
        + desired
        + "\",\"source\":{\"type\":\"rtmp\",\"camera\":null},\"profile\":\"x264-720p\","
        + "\"bitrate_kbps\":2500,\"destination\":\""
        + POCKET_URL
        + "\""
        + (bitrateOverride == null ? "" : ",\"bitrate_override_kbps\":" + bitrateOverride)
        + ",\"overrides\":"
        + overrides
        + "}";
  }

  private static Map<String, Object> staleRecord() {
    Map<String, Object> set = new java.util.LinkedHashMap<>();
    set.put("state", "stopped");
    set.put("source", Map.of("type", "camera", "video", "2ca3:0023:CAM"));
    set.put("profile", "x264-1080p");
    set.put("destination", "srt://old.example.com:4001");
    set.put("bitrate_kbps", 4000);
    set.put("source_ceiling_percent", 60);
    set.put("record", false);
    return set;
  }

  @Test
  void desiredIsWhatTheDeviceIsSetToNotWhatThisApiLastSet() {
    // Changed on the device's own console: the API's record is stale.
    StreamShadow s =
        reporting(
            "{\"test\":"
                + block(
                    "live",
                    "null",
                    "{\"source\":{\"type\":\"rtmp\",\"camera\":null},"
                        + "\"profile\":\"x264-720p\",\"destination\":null,"
                        + "\"source_ceiling_percent\":null,\"record\":null}")
                + "}");
    StreamDescription test = s.commanded("test", staleRecord(), Optional.empty());
    assertEquals(DesiredState.LIVE, test.getDesired().getState());
    assertEquals(rtmp("ingest"), test.getDesired().getSource());
    assertEquals("x264-720p", test.getDesired().getProfile());
    assertNull(test.getDesired().getDestination(), "not overridden: helios.toml's");
    assertInstanceOf(BitrateSetting.ProfileDefaultMember.class, test.getDesired().getBitrate());
    assertNull(test.getDesired().getSourceCeilingPercent());
    assertNull(test.getDesired().isRecord());
    assertEquals(StreamState.WAITING_FOR_INPUT, test.getReported().getState());
  }

  @Test
  void showsEveryOverrideTheDeviceReports() {
    StreamShadow s =
        reporting(
            "{\"test\":"
                + block(
                    "stopped",
                    "2500",
                    "{\"source\":{\"type\":\"camera\",\"video\":\"0bda:5830:CAM1\","
                        + "\"audio\":\"0bda:5830:CAM1\"},\"profile\":null,"
                        + "\"destination\":\""
                        + POCKET_URL
                        + "\",\"source_ceiling_percent\":70,\"record\":true}")
                + "}");
    StreamDescription test = s.commanded("test", staleRecord(), Optional.empty());
    assertEquals(DesiredState.STOPPED, test.getDesired().getState());
    assertEquals(camera("0bda:5830:CAM1", "0bda:5830:CAM1"), test.getDesired().getSource());
    assertNull(test.getDesired().getProfile(), "not overridden");
    assertEquals(POCKET_URL, test.getDesired().getDestination());
    assertEquals(
        BitrateSetting.builder().overrideKbps(2500).build(), test.getDesired().getBitrate());
    assertEquals(70, test.getDesired().getSourceCeilingPercent());
    assertEquals(true, test.getDesired().isRecord());
  }

  @Test
  void leavesTheBitrateOutWhenTheDeviceDoesntReportIt() {
    StreamShadow s = reporting("{\"test\":" + block("live", null, "{}") + "}");
    StreamDescription test = s.commanded("test", staleRecord(), Optional.empty());
    assertNull(test.getDesired().getBitrate());
    assertNull(test.getDesired().getSource());
    assertEquals(DesiredState.LIVE, test.getDesired().getState());
  }

  @Test
  void commandAnswerWinsOverTheShadow() {
    StreamShadow s = reporting("{\"test\":" + block("live", "null", "{}") + "}");
    var answer =
        ShadowJson.parse(
            block("stopped", "null", "{\"profile\":\"x264-480p\"}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    StreamDescription test = s.commanded("test", staleRecord(), Optional.of(answer));
    assertEquals(DesiredState.STOPPED, test.getDesired().getState());
    assertEquals("x264-480p", test.getDesired().getProfile());
  }

  @Test
  void fallsBackToWhatThisApiSetWhenTheDeviceDoesntSay() {
    // Not reported at all.
    StreamDescription unreported =
        reporting("{}").commanded("test", staleRecord(), Optional.empty());
    assertEquals(DesiredState.STOPPED, unreported.getDesired().getState());
    assertEquals("x264-1080p", unreported.getDesired().getProfile());
    assertEquals(
        BitrateSetting.builder().overrideKbps(4000).build(), unreported.getDesired().getBitrate());
    // A Helios before 0.4.0: no overrides.
    StreamDescription old =
        reporting("{\"test\":{\"state\":\"live\",\"desired\":\"live\"}}")
            .commanded("test", staleRecord(), Optional.empty());
    assertEquals(DesiredState.STOPPED, old.getDesired().getState(), "this API's record");
    assertEquals("x264-1080p", old.getDesired().getProfile());
    assertEquals(false, old.getDesired().isRecord());
  }

  @Test
  void readsInputsAndSkipsWhatItCant() {
    StreamShadow s = shadow("stream-shadow-control.json");
    List<Input> inputs = s.inputs();
    assertEquals(5, inputs.size(), inputs.toString());
    CameraInput cam = ((Input.CameraMember) inputs.get(0)).camera();
    assertEquals("0bda:5830:CAM1", cam.getSelector());
    assertEquals("1-1.3", cam.getPort());
    assertEquals("Realtek", cam.getManufacturer());
    assertTrue(cam.isHasAudio());
    assertEquals(1, cam.getFormats().size(), "the incomplete format is dropped");
    assertEquals(List.of(30f, 15f), cam.getFormats().getFirst().getFps());
    assertInstanceOf(Input.AudioMember.class, inputs.get(1));
    RtmpIngestInput ingest = ((Input.RtmpMember) inputs.get(2)).rtmp();
    assertNull(ingest.getPublisher(), "a publisher without since is left out");
    RtmpIngestInput second = ((Input.RtmpMember) inputs.get(3)).rtmp();
    assertEquals("rtmp://192.168.5.31:1935/live/ingest-1", second.getPublishUrl());
    assertEquals(3812, second.getPublisher().getVideoKbps());
    assertEquals("H264", second.getPublisher().getVideoCodec());
    assertInstanceOf(Input.TestMember.class, inputs.get(4));
  }

  @Test
  void checksSourcesAgainstTheInputs() {
    StreamShadow s = shadow("stream-shadow-control.json");
    assertTrue(s.offers(camera("0bda:5830:CAM1", "0bda:5830:CAM1")));
    assertTrue(s.offers(camera("0bda:5830:CAM1", "usb:1-1.4")));
    assertTrue(s.offers(camera("0bda:5830:CAM1", null)));
    assertFalse(s.offers(camera("0bda:5830:CAM1", "usb:9-9")));
    assertFalse(s.offers(camera("usb:2-1", null)));
    assertTrue(s.offers(rtmp("ingest")));
    assertFalse(s.offers(rtmp("ingest-2")));
    assertTrue(s.offers(Source.builder().test(TestSource.builder().build()).build()));
  }

  @Test
  void readsProfilesAndSkipsUnknownModes() {
    StreamShadow s = shadow("stream-shadow-control.json");
    List<ProfileDescription> profiles = s.profiles();
    assertEquals(
        List.of("cam", "hevc"), profiles.stream().map(ProfileDescription::getName).toList());
    assertEquals("1280x720", profiles.get(0).getScale());
    assertNull(profiles.get(1).getScale(), "an empty scale is none");
    assertEquals(BitrateMode.ADAPTIVE, profiles.get(1).getBitrateMode());
    assertTrue(s.hasProfile("hevc"));
    assertFalse(s.hasProfile("odd-not-there"));
  }

  @Test
  void convertsSourcesBothWays() {
    for (Source source :
        List.of(
            rtmp("ingest"),
            rtmp("ingest-3"),
            camera("usb:1-1.3", null),
            camera("0bda:5830:CAM1", "usb:1-1.4"),
            Source.builder().test(TestSource.builder().size("640x360").fps(25).build()).build(),
            Source.builder().test(TestSource.builder().build()).build())) {
      assertEquals(Optional.of(source), StreamShadow.sourceOf(StreamShadow.sourceFields(source)));
    }
    assertEquals(Map.of("type", "rtmp", "camera", 3), StreamShadow.sourceFields(rtmp("ingest-3")));
    assertEquals(Optional.empty(), StreamShadow.sourceOf(Map.of("type", "camera")));
    assertEquals(Optional.empty(), StreamShadow.sourceOf(Map.of("type", "hdmi")));
    assertThrows(
        IllegalArgumentException.class,
        () -> StreamShadow.sourceFields(Source.builder().$unknownMember("x").build()));
    assertFalse(new StreamShadow(null).reported());
    assertEquals(0, new StreamShadow(null).version());
  }
}
