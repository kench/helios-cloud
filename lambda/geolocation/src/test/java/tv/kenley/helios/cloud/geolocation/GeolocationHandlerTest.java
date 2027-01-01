package tv.kenley.helios.cloud.geolocation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GeolocationHandlerTest {
  static SQSEvent.SQSMessage message(String id, String body) {
    SQSEvent.SQSMessage message = new SQSEvent.SQSMessage();
    message.setMessageId(id);
    message.setBody(body);
    return message;
  }

  @Test
  void reportsOnlyMessagesRetriesCanFix() {
    NetworkLocator locator = mock(NetworkLocator.class);
    when(locator.handle("ok", "a")).thenReturn(NetworkLocator.Result.FOUND);
    doThrow(new Geolocator.UnavailableException("BeaconDB answered 503", null))
        .when(locator)
        .handle("retry", "b");
    when(locator.handle("empty", "")).thenReturn(NetworkLocator.Result.DROPPED);
    List<String> errors = new ArrayList<>();
    SQSEvent event = new SQSEvent();
    event.setRecords(List.of(message("ok", "a"), message("retry", "b"), message("empty", null)));

    SQSBatchResponse response =
        new GeolocationHandler(locator, errors::add).handleRequest(event, null);

    assertEquals(1, response.getBatchItemFailures().size());
    assertEquals("retry", response.getBatchItemFailures().getFirst().getItemIdentifier());
    assertEquals(1, errors.size());
    assertFalse(errors.getFirst().contains("00:00:5e"));
  }

  @Test
  void handlesAnEventWithNoRecords() {
    NetworkLocator locator = mock(NetworkLocator.class);
    SQSBatchResponse response =
        new GeolocationHandler(locator, line -> {}).handleRequest(new SQSEvent(), null);
    assertEquals(List.of(), response.getBatchItemFailures());
  }

  @Test
  void needsItsTables() {
    assertThrows(
        IllegalArgumentException.class,
        () -> GeolocationHandler.fromEnvironment(Map.of("DEVICES_TABLE", "Devices")));
    assertThrows(IllegalArgumentException.class, () -> GeolocationHandler.required(Map.of(), "X"));
    assertEquals(
        java.time.Duration.ZERO, GeolocationHandler.REMEMBER_DEVICES, "a deleted device gets none");
  }
}
