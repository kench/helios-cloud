package tv.kenley.helios.cloud.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class StreamMetricsTableTest {
  @Test
  void padsWindowKeysSoTheySortBySeq() {
    assertEquals("W#0000000000000000042", StreamMetricsTable.windowSortKey(42));
    assertEquals("W#9223372036854775807", StreamMetricsTable.windowSortKey(Long.MAX_VALUE));
    assertTrue(
        StreamMetricsTable.windowSortKey(9).compareTo(StreamMetricsTable.windowSortKey(10)) < 0);
    assertThrows(IllegalArgumentException.class, () -> StreamMetricsTable.windowSortKey(-1));
  }

  @Test
  void keysSessions() {
    assertEquals("DEVICE#d-1#STREAM#pocket", StreamMetricsTable.sessionsKey("d-1", "pocket"));
    assertEquals("SESSION#S", StreamMetricsTable.sessionSortKey("S"));
    assertEquals("SESSION#S", StreamMetricsTable.windowsKey("S"));
    assertEquals("SESSION#", StreamMetricsTable.sessionSortKeyPrefix());
  }
}
