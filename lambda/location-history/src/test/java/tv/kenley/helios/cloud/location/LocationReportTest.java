package tv.kenley.helios.cloud.location;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tv.kenley.helios.cloud.common.LocationHistoryTable;

class LocationReportTest {
  static final String THING = "t-01JD5VY2K7M9Q4R6T8V0X2Z4B6";
  static final long RECEIVED_MS = 1_798_748_142_500L;
  static final Instant RECEIVED = Instant.ofEpochMilli(RECEIVED_MS);

  /** A made-up position (LLD 10, section 5's example), never a real device's. */
  static final String FIX =
      "{\"mode\":\"3d\",\"time\":\"2026-12-31T20:15:42.000Z\",\"lat\":37.4219983,"
          + "\"lon\":-122.084,\"alt_msl_m\":30.2,\"speed_mps\":0.0,\"track_deg\":84.6,"
          + "\"climb_mps\":0.0,\"eph_m\":17.1,\"epv_m\":18.4}";

  static String message(String fix, String extra) {
    return "{\"fix\":"
        + fix
        + ",\"topic_thing\":\""
        + THING
        + "\",\"received_at\":"
        + RECEIVED_MS
        + extra
        + "}";
  }

  @Test
  void readsFullFixes() {
    LocationReport report = LocationReport.parse(message(FIX, ",\"satellites_used\":9"));

    assertEquals(THING, report.thing());
    assertEquals(RECEIVED, report.receivedAt());
    assertEquals("3d", report.mode());
    assertEquals(Instant.parse("2026-12-31T20:15:42Z"), report.time());
    assertEquals(37.4219983, report.latitude());
    assertEquals(-122.084, report.longitude());
    assertEquals(
        Map.of(
            LocationHistoryTable.ALTITUDE_M, 30.2,
            LocationHistoryTable.SPEED_MPS, 0.0,
            LocationHistoryTable.TRACK_DEG, 84.6,
            LocationHistoryTable.CLIMB_MPS, 0.0,
            LocationHistoryTable.HORIZONTAL_ERROR_M, 17.1,
            LocationHistoryTable.VERTICAL_ERROR_M, 18.4),
        report.figures());
    assertEquals(9, report.satellitesUsed());
    assertNull(report.quality(), "Helios before LLD 18 sends none");
  }

  @Test
  void readsTheQualityItKnows() {
    String good = "{\"mode\":\"3d\",\"lat\":1.5,\"lon\":2.5,\"quality\":\"good\"}";
    assertEquals("good", LocationReport.parse(message(good, "")).quality());
    for (String other : new String[] {"\"excellent\"", "3", "null"}) {
      String fix = "{\"mode\":\"3d\",\"lat\":1.5,\"lon\":2.5,\"quality\":" + other + "}";
      assertNull(LocationReport.parse(message(fix, "")).quality(), other);
    }
  }

  @Test
  void readsA2dFixWithOnlyItsPosition() {
    LocationReport report =
        LocationReport.parse(message("{\"mode\":\"2d\",\"lat\":-33.5,\"lon\":151.25}", ""));

    assertEquals("2d", report.mode());
    assertEquals(RECEIVED, report.time(), "no time: when it was received");
    assertEquals(Map.of(), report.figures());
    assertNull(report.satellitesUsed());
  }

  @ParameterizedTest
  @ValueSource(strings = {"\"yesterday\"", "12", "\"+10000-01-01T00:00:00Z\""})
  void takesTheReceivedTimeForTimesItCantUse(String time) {
    String fix = "{\"mode\":\"3d\",\"time\":" + time + ",\"lat\":1.5,\"lon\":2.5}";
    assertEquals(RECEIVED, LocationReport.parse(message(fix, "")).time());
  }

  @Test
  void leavesOutFiguresThatArentNumbers() {
    String fix = "{\"mode\":\"3d\",\"lat\":1.5,\"lon\":2.5,\"alt_msl_m\":\"high\",\"eph_m\":3}";
    LocationReport report = LocationReport.parse(message(fix, ",\"satellites_used\":-1"));

    assertEquals(Map.of(LocationHistoryTable.HORIZONTAL_ERROR_M, 3.0), report.figures());
    assertNull(report.satellitesUsed());
    assertNull(LocationReport.parse(message(fix, ",\"satellites_used\":2.5")).satellitesUsed());
    assertNull(LocationReport.parse(message(fix, ",\"satellites_used\":\"9\"")).satellitesUsed());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "[]",
        "not json",
        "{\"fix\":{\"mode\":\"3d\",\"lat\":1,\"lon\":2},\"received_at\":1}",
        "{\"fix\":{\"mode\":\"3d\",\"lat\":1,\"lon\":2},\"topic_thing\":\"t 1\",\"received_at\":1}",
        "{\"fix\":{\"mode\":\"3d\",\"lat\":1,\"lon\":2},\"topic_thing\":\"t-1\"}",
        "{\"fix\":{\"mode\":\"3d\"},\"topic_thing\":\"t\",\"received_at\":\"1\"}",
        "{\"topic_thing\":\"t-1\",\"received_at\":1}",
        "{\"fix\":\"3d\",\"topic_thing\":\"t-1\",\"received_at\":1}",
      })
  void dropsMessagesThatArentFromTheRule(String body) {
    assertThrows(LocationReport.InvalidReportException.class, () -> LocationReport.parse(body));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"mode\":\"none\"}",
        "{\"mode\":\"1d\",\"lat\":1,\"lon\":2}",
        "{\"lat\":1,\"lon\":2}",
        "{\"mode\":\"3d\",\"lon\":2}",
        "{\"mode\":\"3d\",\"lat\":1}",
        "{\"mode\":\"3d\",\"lat\":90.5,\"lon\":2}",
        "{\"mode\":\"3d\",\"lat\":-90.5,\"lon\":2}",
        "{\"mode\":\"3d\",\"lat\":1,\"lon\":180.5}",
        "{\"mode\":\"3d\",\"lat\":1,\"lon\":-180.5}",
        "{\"mode\":\"3d\",\"lat\":\"1\",\"lon\":2}",
      })
  void dropsFixesWithoutPositions(String fix) {
    assertThrows(
        LocationReport.InvalidReportException.class, () -> LocationReport.parse(message(fix, "")));
  }
}
