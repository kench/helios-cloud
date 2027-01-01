package tv.kenley.helios.cloud.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class LocationHistoryTableTest {
  @Test
  void keysDevicesFixesByTime() {
    assertEquals("DEVICE#d-1", LocationHistoryTable.deviceKey("d-1"));
    assertEquals(
        "T#2026-12-31T20:15:42.000Z",
        LocationHistoryTable.sortKey(Instant.parse("2026-12-31T20:15:42Z")));
    assertEquals(
        "T#2026-12-31T20:15:42.123Z",
        LocationHistoryTable.sortKey(Instant.parse("2026-12-31T20:15:42.123456Z")));
  }

  @Test
  void sortKeysSortByTime() {
    // Without the fixed three digits, ...42Z would sort after ...42.5Z.
    String whole = LocationHistoryTable.sortKey(Instant.parse("2026-12-31T20:15:42Z"));
    String half = LocationHistoryTable.sortKey(Instant.parse("2026-12-31T20:15:42.5Z"));
    assertTrue(whole.compareTo(half) < 0);
  }

  @Test
  void refusesUnsortableYears() {
    assertThrows(
        IllegalArgumentException.class,
        () -> LocationHistoryTable.sortKey(Instant.parse("+10000-01-01T00:00:00Z")));
    assertThrows(
        IllegalArgumentException.class,
        () -> LocationHistoryTable.sortKey(Instant.parse("-0001-12-31T00:00:00Z")));
  }
}
