package tv.kenley.helios.cloud.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

final class SessionRecordTest {
  static final String SESSION = "01JDA0000000000000000000S1";

  static SessionRecord record(Instant endedAt, Double max) {
    return new SessionRecord(
        "d-1",
        "pocket",
        SESSION,
        "kenley",
        "srtla",
        "up",
        Instant.parse("2026-12-28T20:00:00Z"),
        Instant.parse("2026-12-28T20:00:20Z"),
        endedAt,
        1,
        2,
        20_000,
        120_200.0,
        20,
        max,
        3,
        max,
        6,
        0,
        Map.of("up", 20_000L),
        Map.of(
            "wlan0",
            new SessionRecord.Link("wifi", 20, 0, 904.0, 20, max, 60_010.0, 20, max, 6, 7_620_000)),
        2);
  }

  @Test
  void roundTripsThroughAnItem() {
    for (SessionRecord record :
        new SessionRecord[] {
          record(Instant.parse("2026-12-28T20:00:20Z"), 1.0e10), record(null, null)
        }) {
      assertEquals(record, SessionRecord.fromItem(record.toItem()));
    }
  }

  @Test
  void keysAndExpiresTheItem() {
    Map<String, AttributeValue> item = record(null, 6400.0).toItem();

    assertEquals("DEVICE#d-1#STREAM#pocket", item.get("pk").s());
    assertEquals("SESSION#" + SESSION, item.get("sk").s());
    // 28 days after the latest window.
    assertEquals(
        Instant.parse("2027-01-25T20:00:20Z").getEpochSecond(),
        Long.parseLong(item.get("expires_at").n()));
    // Plain digits, never an exponent.
    assertEquals("10000000000", record(null, 1.0e10).toItem().get("bitrate_max").n());
  }

  @Test
  void countsMissingWindows() {
    assertEquals(0, record(null, null).windowsMissing());
  }

  @Test
  void refusesAnItemWithoutItsKeys() {
    Map<String, AttributeValue> item = new HashMap<>(record(null, null).toItem());
    item.remove("started_at");

    assertThrows(IllegalArgumentException.class, () -> SessionRecord.fromItem(item));
  }
}
