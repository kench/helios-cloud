package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PresenceHandlerTest {
  static final String THING = DeviceDirectoryTest.THING;
  static final long AT = 1_765_476_000_123L;

  final DevicePresence presence = mock(DevicePresence.class);
  final List<String> logged = new ArrayList<>();
  final PresenceHandler handler = new PresenceHandler(presence, logged::add);

  static Map<String, Object> event(String type) {
    Map<String, Object> event = new HashMap<>();
    event.put("clientId", THING);
    event.put("eventType", type);
    // As the Lambda runtime deserializes a JSON number this size.
    event.put("timestamp", AT);
    return event;
  }

  @Test
  void recordsConnect() {
    when(presence.record(THING, true, Instant.ofEpochMilli(AT))).thenReturn(true);

    assertNull(handler.handleRequest(event("connected"), null));

    verify(presence).record(THING, true, Instant.ofEpochMilli(AT));
    assertEquals(List.of("presence " + THING + " connected"), logged);
  }

  @Test
  void recordsDisconnect() {
    Map<String, Object> event = event("disconnected");
    event.put("disconnectReason", "CONNECTION_LOST");
    // A timestamp the runtime gave as a smaller number type.
    event.put("timestamp", (double) AT);

    handler.handleRequest(event, null);

    verify(presence).record(THING, false, Instant.ofEpochMilli(AT));
    assertEquals(
        List.of(
            "presence "
                + THING
                + " disconnected ignored: not a device, or older than the one recorded"),
        logged);
  }

  @Test
  void replacedSessionIsntDisconnect() {
    Map<String, Object> event = event("disconnected");
    event.put("disconnectReason", PresenceHandler.DUPLICATE_CLIENT_ID);

    handler.handleRequest(event, null);

    verify(presence, never()).record(anyString(), anyBoolean(), any());
    assertEquals(List.of("presence ignored: " + THING + " connected again"), logged);
  }

  @Test
  void ignoresOtherEvents() {
    Map<String, Object> subscribed = event("subscribed");
    Map<String, Object> noClient = event("connected");
    noClient.remove("clientId");
    Map<String, Object> noTime = event("connected");
    noTime.put("timestamp", "soon");

    for (Map<String, Object> event :
        List.of(subscribed, noClient, noTime, Map.<String, Object>of())) {
      handler.handleRequest(event, null);
    }

    verify(presence, never()).record(anyString(), anyBoolean(), any());
    assertEquals(4, logged.size());
  }

  @Test
  void needsTheDevicesTable() {
    // The default constructor reads DEVICES_TABLE, which tests don't set.
    assertThrows(IllegalArgumentException.class, PresenceHandler::new);
  }
}
