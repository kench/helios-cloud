package tv.kenley.helios.cloud.location;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputExceededException;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import tv.kenley.helios.cloud.common.DeviceLookup;

class LocationRecorderTest {
  static final String DEVICE = "d-01JD5VY2K7M9Q4R6T8V0X2Z4B6";
  static final String THING = LocationReportTest.THING;

  final DeviceLookup devices = mock(DeviceLookup.class);
  final DynamoDbClient db = mock(DynamoDbClient.class);
  final List<String> log = new ArrayList<>();
  final LocationRecorder recorder = new LocationRecorder(devices, db, "Locations", log::add);

  Map<String, AttributeValue> stored() {
    ArgumentCaptor<PutItemRequest> put = ArgumentCaptor.forClass(PutItemRequest.class);
    verify(db).putItem(put.capture());
    assertEquals("Locations", put.getValue().tableName());
    return put.getValue().item();
  }

  @Test
  void storesFixesUnderTheirDeviceAndTime() {
    when(devices.deviceId(THING)).thenReturn(Optional.of(DEVICE));

    assertEquals(
        LocationRecorder.Result.STORED,
        recorder.handle(
            "m-1", LocationReportTest.message(LocationReportTest.FIX, ",\"satellites_used\":9")));

    Map<String, AttributeValue> item = stored();
    assertEquals("DEVICE#" + DEVICE, item.get("pk").s());
    assertEquals("T#2026-12-31T20:15:42.000Z", item.get("sk").s());
    assertEquals(DEVICE, item.get("device_id").s());
    assertEquals("3d", item.get("mode").s());
    assertEquals("2026-12-31T20:15:42Z", item.get("time").s());
    assertEquals("37.4219983", item.get("latitude").n());
    assertEquals("-122.084", item.get("longitude").n());
    assertEquals("30.2", item.get("altitude_m").n());
    assertEquals("0", item.get("speed_mps").n());
    assertEquals("84.6", item.get("track_deg").n());
    assertEquals("0", item.get("climb_mps").n());
    assertEquals("17.1", item.get("horizontal_error_m").n());
    assertEquals("18.4", item.get("vertical_error_m").n());
    assertEquals("9", item.get("satellites_used").n());
    assertEquals("2026-12-31T20:15:42.500Z", item.get("received_at").s());
    // 30 days after it was received.
    assertEquals(
        Long.toString(LocationReportTest.RECEIVED.getEpochSecond() + 30 * 86_400),
        item.get("expires_at").n());
    assertEquals("gps", item.get("source").s());
    assertFalse(item.containsKey("quality"), "the fix says none");
    assertEquals(17, item.size());

    String line = log.getFirst();
    assertTrue(line.contains("\"result\":\"stored\""), line);
    assertTrue(line.contains(DEVICE), line);
    assertFalse(line.contains("37.42") || line.contains("122.08"), "no position in logs: " + line);
  }

  @Test
  void writesSmallFiguresAsPlainNumbers() {
    when(devices.deviceId(THING)).thenReturn(Optional.of(DEVICE));
    String fix = "{\"mode\":\"2d\",\"lat\":0.00001,\"lon\":-0.00002,\"speed_mps\":1e-7}";

    recorder.handle("m-1", LocationReportTest.message(fix, ""));

    Map<String, AttributeValue> item = stored();
    assertEquals("0.00001", item.get("latitude").n());
    assertEquals("-0.00002", item.get("longitude").n());
    assertEquals("0.0000001", item.get("speed_mps").n());
    assertFalse(item.containsKey("satellites_used"));
  }

  @Test
  void keepsTheQualityTheDeviceJudged() {
    when(devices.deviceId(THING)).thenReturn(Optional.of(DEVICE));
    String fix = "{\"mode\":\"3d\",\"lat\":1.5,\"lon\":2.5,\"quality\":\"poor\"}";

    recorder.handle("m-1", LocationReportTest.message(fix, ""));

    Map<String, AttributeValue> item = stored();
    assertEquals("poor", item.get("quality").s());
    assertEquals("gps", item.get("source").s());
  }

  @Test
  void dropsInvalidMessagesAndUnknownThings() {
    when(devices.deviceId(THING)).thenReturn(Optional.empty());

    assertEquals(LocationRecorder.Result.DROPPED, recorder.handle("m-1", "{}"));
    assertEquals(
        LocationRecorder.Result.DROPPED,
        recorder.handle("m-2", LocationReportTest.message(LocationReportTest.FIX, "")));

    verify(db, never()).putItem(any(PutItemRequest.class));
    assertTrue(log.get(0).contains("\"result\":\"dropped\""), log.get(0));
    assertTrue(log.get(1).contains("not a registered device"), log.get(1));
    assertFalse(log.get(1).contains("37.42"), log.get(1));
  }

  @Test
  void throwsWhenTheWriteFailsSoSqsRetries() {
    when(devices.deviceId(THING)).thenReturn(Optional.of(DEVICE));
    when(db.putItem(any(PutItemRequest.class)))
        .thenThrow(ProvisionedThroughputExceededException.builder().message("slow down").build());

    assertThrows(
        ProvisionedThroughputExceededException.class,
        () -> recorder.handle("m-1", LocationReportTest.message(LocationReportTest.FIX, "")));
    verify(db, times(1)).putItem(any(PutItemRequest.class));
  }
}
