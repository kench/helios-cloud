package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.smithy.java.framework.model.ValidationException;
import tv.kenley.helios.cloud.common.LocationHistoryTable;
import tv.kenley.helios.cloud.control.model.DeviceLocationRecord;
import tv.kenley.helios.cloud.control.model.DeviceNotFound;
import tv.kenley.helios.cloud.control.model.DeviceRole;
import tv.kenley.helios.cloud.control.model.DeviceStatus;
import tv.kenley.helios.cloud.control.model.DeviceSummary;
import tv.kenley.helios.cloud.control.model.GpsFix;
import tv.kenley.helios.cloud.control.model.GpsFixMode;
import tv.kenley.helios.cloud.control.model.GpsFixQuality;
import tv.kenley.helios.cloud.control.model.ListDeviceLocationsInput;
import tv.kenley.helios.cloud.control.model.ListDeviceLocationsOutput;
import tv.kenley.helios.cloud.control.model.LocationSource;
import tv.kenley.helios.cloud.control.model.NetworkLocation;
import tv.kenley.helios.cloud.control.model.NetworkLocationResult;

class LocationHistoryReaderTest {
  static final String ID = DeviceDirectoryTest.ID;
  static final Instant NOW = Instant.parse("2027-01-01T18:00:00Z");

  /**
   * An in-memory table for the reader's queries: the key range, the {@code expires_at} filter, the
   * order and the limit (before the filter). As DynamoDB, it gives a {@code LastEvaluatedKey}
   * whenever the limit stopped it, even if nothing is left.
   */
  static final class FakeTable implements DynamoDbClient {
    final NavigableMap<String, Map<String, AttributeValue>> items = new TreeMap<>();
    final List<QueryRequest> queries = new ArrayList<>();

    void put(Map<String, AttributeValue> item) {
      items.put(item.get("pk").s() + "|" + item.get("sk").s(), item);
    }

    @Override
    public GetItemResponse getItem(GetItemRequest request) {
      return GetItemResponse.builder()
          .item(items.get(request.key().get("pk").s() + "|" + request.key().get("sk").s()))
          .build();
    }

    @Override
    public QueryResponse query(QueryRequest request) {
      queries.add(request);
      assertEquals("pk = :pk AND sk BETWEEN :first AND :last", request.keyConditionExpression());
      assertEquals("expires_at > :now", request.filterExpression());
      Map<String, AttributeValue> values = request.expressionAttributeValues();
      String first = values.get(":first").s();
      String last = values.get(":last").s();
      List<Map<String, AttributeValue>> matching = new ArrayList<>();
      for (Map<String, AttributeValue> item : items.values()) {
        String sk = item.get("sk").s();
        if (item.get("pk").equals(values.get(":pk"))
            && sk.compareTo(first) >= 0
            && sk.compareTo(last) <= 0) {
          matching.add(item);
        }
      }
      if (Boolean.FALSE.equals(request.scanIndexForward())) {
        Collections.reverse(matching);
      }
      if (request.hasExclusiveStartKey()) {
        String after = request.exclusiveStartKey().get("sk").s();
        boolean forward = !Boolean.FALSE.equals(request.scanIndexForward());
        matching.removeIf(item ->
            forward
                ? item.get("sk").s().compareTo(after) <= 0
                : item.get("sk").s().compareTo(after) >= 0);
      }
      int limit = request.limit() == null ? Integer.MAX_VALUE : request.limit();
      List<Map<String, AttributeValue>> scanned =
          matching.subList(0, Math.min(limit, matching.size()));
      long now = Long.parseLong(values.get(":now").n());
      List<Map<String, AttributeValue>> returned =
          scanned.stream()
              .filter(item -> Long.parseLong(item.get("expires_at").n()) > now)
              .toList();
      QueryResponse.Builder response =
          QueryResponse.builder().items(returned).scannedCount(scanned.size());
      if (!scanned.isEmpty() && scanned.size() == limit) {
        Map<String, AttributeValue> lastItem = scanned.getLast();
        response.lastEvaluatedKey(Map.of("pk", lastItem.get("pk"), "sk", lastItem.get("sk")));
      }
      return response.build();
    }

    @Override
    public String serviceName() {
      return "dynamodb";
    }

    @Override
    public void close() {}
  }

  final FakeTable table = new FakeTable();
  final DeviceDirectory devices = mock(DeviceDirectory.class);
  final LocationHistoryReader reader =
      new LocationHistoryReader(
          devices, table, "helios-location-history", Clock.fixed(NOW, ZoneOffset.UTC));

  @BeforeEach
  void setUp() {
    when(devices.get(ID))
        .thenReturn(
            Optional.of(
                DeviceSummary.builder()
                    .deviceId(ID)
                    .thingName(DeviceDirectoryTest.THING)
                    .role(DeviceRole.TRANSCODER)
                    .status(DeviceStatus.ACTIVE)
                    .build()));
  }

  /** A fix as the location-history Lambda writes it, at a made-up position, never a real one. */
  static Map<String, AttributeValue> item(String device, Instant time, Instant received) {
    Map<String, AttributeValue> item = new HashMap<>();
    item.put("pk", AttributeValue.fromS(LocationHistoryTable.deviceKey(device)));
    item.put("sk", AttributeValue.fromS(LocationHistoryTable.sortKey(time)));
    item.put(LocationHistoryTable.DEVICE, AttributeValue.fromS(device));
    item.put(LocationHistoryTable.MODE, AttributeValue.fromS("3d"));
    item.put(LocationHistoryTable.TIME, AttributeValue.fromS(time.toString()));
    item.put(LocationHistoryTable.LATITUDE, AttributeValue.fromN("37.4219983"));
    item.put(LocationHistoryTable.LONGITUDE, AttributeValue.fromN("-122.084"));
    item.put(LocationHistoryTable.RECEIVED_AT, AttributeValue.fromS(received.toString()));
    item.put(
        LocationHistoryTable.EXPIRES_AT,
        AttributeValue.fromN(
            Long.toString(received.plus(LocationHistoryTable.RETENTION).getEpochSecond())));
    return item;
  }

  /** {@code count} fixes, a minute apart, ending an hour ago. */
  void fixes(int count) {
    for (int i = 0; i < count; i++) {
      Instant time = NOW.minusSeconds(3600 + 60L * i);
      table.put(item(ID, time, time.plusMillis(300)));
    }
  }

  static ListDeviceLocationsInput.Builder input() {
    return ListDeviceLocationsInput.builder().deviceId(ID);
  }

  @Test
  void readsFixesNewestFirst() {
    Map<String, AttributeValue> full =
        item(ID, Instant.parse("2027-01-01T17:00:00.250Z"), Instant.parse("2027-01-01T17:00:01Z"));
    full.put(LocationHistoryTable.MODE, AttributeValue.fromS("2d"));
    full.put(LocationHistoryTable.ALTITUDE_M, AttributeValue.fromN("30.2"));
    full.put(LocationHistoryTable.SPEED_MPS, AttributeValue.fromN("0"));
    full.put(LocationHistoryTable.TRACK_DEG, AttributeValue.fromN("84.6"));
    full.put(LocationHistoryTable.CLIMB_MPS, AttributeValue.fromN("-0.5"));
    full.put(LocationHistoryTable.HORIZONTAL_ERROR_M, AttributeValue.fromN("17.1"));
    full.put(LocationHistoryTable.VERTICAL_ERROR_M, AttributeValue.fromN("18.4"));
    full.put(LocationHistoryTable.SATELLITES_USED, AttributeValue.fromN("9"));
    table.put(full);
    table.put(
        item(ID, Instant.parse("2027-01-01T16:00:00Z"), Instant.parse("2027-01-01T16:00:01Z")));

    ListDeviceLocationsOutput output = reader.list(input().build());

    assertEquals(
        List.of(
            DeviceLocationRecord.builder()
                .fix(
                    GpsFix.builder()
                        .mode(GpsFixMode.TWO_D)
                        .time(Instant.parse("2027-01-01T17:00:00.250Z"))
                        .latitude(37.4219983)
                        .longitude(-122.084)
                        .altitudeM(30.2)
                        .speedMps(0.0)
                        .trackDeg(84.6)
                        .climbMps(-0.5)
                        .horizontalErrorM(17.1)
                        .verticalErrorM(18.4)
                        .build())
                .satellitesUsed(9)
                .receivedAt(Instant.parse("2027-01-01T17:00:01Z"))
                .build(),
            DeviceLocationRecord.builder()
                .fix(
                    GpsFix.builder()
                        .mode(GpsFixMode.THREE_D)
                        .time(Instant.parse("2027-01-01T16:00:00Z"))
                        .latitude(37.4219983)
                        .longitude(-122.084)
                        .build())
                .receivedAt(Instant.parse("2027-01-01T16:00:01Z"))
                .build()),
        output.getLocations());
    assertNull(output.getNextToken());
    QueryRequest query = table.queries.getFirst();
    assertEquals("helios-location-history", query.tableName());
    assertEquals(Boolean.FALSE, query.scanIndexForward());
    assertEquals(LocationHistoryReader.DEFAULT_RESULTS, query.limit());
    Map<String, AttributeValue> values = query.expressionAttributeValues();
    assertEquals("DEVICE#" + ID, values.get(":pk").s());
    assertEquals("T#2026-12-02T18:00:00.000Z", values.get(":first").s(), "30 days back");
    assertEquals("T#2027-01-01T17:59:59.999Z", values.get(":last").s(), "until now");
    assertEquals(Long.toString(NOW.getEpochSecond()), values.get(":now").n());
  }

  @Test
  void readsOnlyItsOwnDevice() {
    String other = "d-01JD5VY2K7M9Q4R6T8V0X2Z4B7";
    table.put(item(other, NOW.minusSeconds(60), NOW.minusSeconds(59)));

    assertEquals(List.of(), reader.list(input().build()).getLocations());
  }

  @Test
  void keepsToTheRange() {
    Instant start = Instant.parse("2027-01-01T16:00:00Z");
    Instant end = Instant.parse("2027-01-01T17:00:00Z");
    table.put(item(ID, start.minusMillis(1), NOW));
    table.put(item(ID, start, NOW));
    table.put(item(ID, end.minusMillis(1), NOW));
    table.put(item(ID, end, NOW));

    List<DeviceLocationRecord> got =
        reader.list(input().startTime(start).endTime(end).build()).getLocations();

    assertEquals(
        List.of(end.minusMillis(1), start), got.stream().map(r -> r.getFix().getTime()).toList());
  }

  @Test
  void keepsFixesWithinAnEndBetweenMilliseconds() {
    Instant end = Instant.parse("2027-01-01T17:00:00.000500Z");
    table.put(item(ID, Instant.parse("2027-01-01T17:00:00Z"), NOW));

    assertEquals(
        1,
        reader
            .list(input().startTime(end.minusSeconds(60)).endTime(end).build())
            .getLocations()
            .size());
  }

  @Test
  void pagesThroughTheHistory() {
    fixes(5);
    List<Instant> seen = new ArrayList<>();
    String token = null;
    int pages = 0;
    do {
      ListDeviceLocationsOutput page = reader.list(input().maxResults(2).nextToken(token).build());
      page.getLocations().forEach(r -> seen.add(r.getFix().getTime()));
      token = page.getNextToken();
      pages++;
    } while (token != null);

    assertEquals(5, seen.size());
    assertEquals(seen.stream().sorted(Collections.reverseOrder()).toList(), seen);
    assertEquals(3, pages);
  }

  @Test
  void leavesOutExpiredFixesTheTableStillHas() {
    fixes(3);
    // Received 31 days ago, with a fix time that says it's recent: TTL hasn't deleted it yet.
    table.put(
        item(
            ID,
            NOW.minusSeconds(30),
            NOW.minus(LocationHistoryTable.RETENTION).minusSeconds(86_400)));

    ListDeviceLocationsOutput output = reader.list(input().maxResults(3).build());

    assertEquals(3, output.getLocations().size(), "fills the page past the expired item");
    assertEquals(2, table.queries.size());
  }

  @Test
  void endsEarlyAfterTooManyQueries() {
    for (int i = 0; i < 20; i++) {
      Instant time = NOW.minusSeconds(60 + i);
      table.put(item(ID, time, NOW.minus(LocationHistoryTable.RETENTION).minusSeconds(60)));
    }

    ListDeviceLocationsOutput output = reader.list(input().maxResults(1).build());

    assertEquals(List.of(), output.getLocations());
    assertNotNull(output.getNextToken(), "the caller can go on");
    assertEquals(LocationHistoryReader.MAX_QUERIES, table.queries.size());
  }

  @Test
  void refusesRangesThatEndFirst() {
    Instant time = Instant.parse("2027-01-01T16:00:00Z");
    assertThrows(
        ValidationException.class,
        () -> reader.list(input().startTime(time).endTime(time).build()));
    assertThrows(
        ValidationException.class,
        () -> reader.list(input().startTime(NOW.plusSeconds(60)).build()),
        "absent, the end is now: before the start");
    assertTrue(table.queries.isEmpty());
  }

  @Test
  void refusesTokensItDidntGive() {
    fixes(1);
    for (String token : List.of("%%%", "bm90IGEgdGltZQ", "MjAyNy0wMS0wMVQxNjowMDowMFo")) {
      assertThrows(
          ValidationException.class, () -> reader.list(input().nextToken(token).build()), token);
    }
    // A time outside the range asked for: from another call.
    String later =
        java.util.Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                "2027-01-02T00:00:00.000Z".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    assertThrows(ValidationException.class, () -> reader.list(input().nextToken(later).build()));
    assertTrue(table.queries.isEmpty());
  }

  @Test
  void readsNothingOutsideTheTablesYears() {
    ListDeviceLocationsOutput output =
        reader.list(
            input()
                .startTime(Instant.parse("+10000-01-01T00:00:00Z"))
                .endTime(Instant.parse("+10001-01-01T00:00:00Z"))
                .build());

    assertEquals(List.of(), output.getLocations());
    assertTrue(table.queries.isEmpty());
  }

  @Test
  void clampsRangesToTheTablesYears() {
    reader.list(
        input()
            .startTime(Instant.parse("-0100-01-01T00:00:00Z"))
            .endTime(Instant.parse("+10001-01-01T00:00:00Z"))
            .build());

    Map<String, AttributeValue> values = table.queries.getFirst().expressionAttributeValues();
    assertEquals("T#0000-01-01T00:00:00.000Z", values.get(":first").s());
    assertEquals("T#9999-12-31T23:59:59.999Z", values.get(":last").s());
  }

  @Test
  void needsTheDevice() {
    assertThrows(
        DeviceNotFound.class,
        () -> reader.list(ListDeviceLocationsInput.builder().deviceId("d-unknown").build()));
  }

  @Test
  void skipsItemsMissingWhatRecordsNeed() {
    Map<String, AttributeValue> good = item(ID, NOW.minusSeconds(60), NOW.minusSeconds(59));
    for (String attribute :
        List.of(
            LocationHistoryTable.MODE,
            LocationHistoryTable.LATITUDE,
            LocationHistoryTable.LONGITUDE,
            LocationHistoryTable.RECEIVED_AT)) {
      Map<String, AttributeValue> without = new HashMap<>(good);
      without.remove(attribute);
      assertEquals(Optional.empty(), LocationHistoryReader.record(without), attribute);
    }
    Map<String, AttributeValue> none = new HashMap<>(good);
    none.put(LocationHistoryTable.MODE, AttributeValue.fromS("none"));
    assertEquals(Optional.empty(), LocationHistoryReader.record(none));
    Map<String, AttributeValue> text = new HashMap<>(good);
    text.put(LocationHistoryTable.LATITUDE, AttributeValue.fromS("37.4"));
    assertEquals(Optional.empty(), LocationHistoryReader.record(text));
    Map<String, AttributeValue> badTime = new HashMap<>(good);
    badTime.put(LocationHistoryTable.RECEIVED_AT, AttributeValue.fromS("yesterday"));
    assertEquals(Optional.empty(), LocationHistoryReader.record(badTime));
  }

  @Test
  void fallsBackAndLeavesOutWhatItCantRead() {
    Map<String, AttributeValue> item = item(ID, NOW.minusSeconds(60), NOW.minusSeconds(59));
    item.put(LocationHistoryTable.TIME, AttributeValue.fromS("not a time"));
    item.put(LocationHistoryTable.ALTITUDE_M, AttributeValue.fromN("NaN"));
    item.put(LocationHistoryTable.SPEED_MPS, AttributeValue.fromN("fast"));
    item.put(LocationHistoryTable.SATELLITES_USED, AttributeValue.fromN("2.5"));

    DeviceLocationRecord record = LocationHistoryReader.record(item).orElseThrow();

    assertEquals(NOW.minusSeconds(59), record.getFix().getTime(), "the received time");
    assertNull(record.getFix().getAltitudeM());
    assertNull(record.getFix().getSpeedMps());
    assertNull(record.getSatellitesUsed());
  }

  /** The geolocation Lambda's latest-lookup item, at a made-up position. */
  static Map<String, AttributeValue> lookup(String result, Instant scanned, Instant expires) {
    Map<String, AttributeValue> item = new HashMap<>();
    item.put("pk", AttributeValue.fromS(LocationHistoryTable.deviceKey(ID)));
    item.put("sk", AttributeValue.fromS(LocationHistoryTable.NETWORK_LATEST));
    item.put(LocationHistoryTable.RESULT, AttributeValue.fromS(result));
    item.put(LocationHistoryTable.SCANNED_AT, AttributeValue.fromS(scanned.toString()));
    item.put(LocationHistoryTable.WIFI_ACCESS_POINTS, AttributeValue.fromN("12"));
    item.put(LocationHistoryTable.BLUETOOTH_BEACONS, AttributeValue.fromN("3"));
    item.put(LocationHistoryTable.PROVIDER, AttributeValue.fromS("beacondb"));
    item.put(
        LocationHistoryTable.EXPIRES_AT,
        AttributeValue.fromN(Long.toString(expires.getEpochSecond())));
    if (result.equals("found")) {
      item.put(LocationHistoryTable.LATITUDE, AttributeValue.fromN("-33.5"));
      item.put(LocationHistoryTable.LONGITUDE, AttributeValue.fromN("151.25"));
      item.put(LocationHistoryTable.HORIZONTAL_ERROR_M, AttributeValue.fromN("42.5"));
    }
    return item;
  }

  @Test
  void readsWhereEachPositionCameFrom() {
    Map<String, AttributeValue> gps = item(ID, NOW.minusSeconds(120), NOW.minusSeconds(119));
    gps.put(LocationHistoryTable.SOURCE, AttributeValue.fromS("gps"));
    gps.put(LocationHistoryTable.QUALITY, AttributeValue.fromS("poor"));
    table.put(gps);
    Map<String, AttributeValue> network = item(ID, NOW.minusSeconds(60), NOW.minusSeconds(60));
    network.put(LocationHistoryTable.SOURCE, AttributeValue.fromS("network"));
    network.put(LocationHistoryTable.MODE, AttributeValue.fromS("2d"));
    network.put(LocationHistoryTable.HORIZONTAL_ERROR_M, AttributeValue.fromN("42.5"));
    table.put(network);
    table.put(item(ID, NOW.minusSeconds(180), NOW.minusSeconds(179)));
    table.put(lookup("found", NOW.minusSeconds(60), NOW.plusSeconds(86_400)));

    List<DeviceLocationRecord> got = reader.list(input().build()).getLocations();

    assertEquals(3, got.size(), "the latest-lookup item isn't a position");
    assertEquals(LocationSource.NETWORK, got.get(0).getSource());
    assertEquals(42.5, got.get(0).getFix().getHorizontalErrorM());
    assertNull(got.get(0).getFix().getQuality());
    assertEquals(LocationSource.GPS, got.get(1).getSource());
    assertEquals(GpsFixQuality.POOR, got.get(1).getFix().getQuality());
    assertNull(got.get(2).getSource(), "rows from before LLD 18 have none");
  }

  @Test
  void leavesOutValuesItDoesntKnow() {
    Map<String, AttributeValue> odd = item(ID, NOW.minusSeconds(60), NOW.minusSeconds(59));
    odd.put(LocationHistoryTable.SOURCE, AttributeValue.fromS("satellite-phone"));
    odd.put(LocationHistoryTable.QUALITY, AttributeValue.fromS("excellent"));

    DeviceLocationRecord record = LocationHistoryReader.record(odd).orElseThrow();

    assertNull(record.getSource());
    assertNull(record.getFix().getQuality());
  }

  @Test
  void readsTheLatestNetworkLookup() {
    assertEquals(Optional.empty(), reader.networkLocation(ID), "none yet");
    table.put(lookup("found", NOW.minusSeconds(600), NOW.plusSeconds(86_400)));

    assertEquals(
        Optional.of(
            NetworkLocation.builder()
                .result(NetworkLocationResult.FOUND)
                .latitude(-33.5)
                .longitude(151.25)
                .accuracyM(42.5)
                .scannedAt(NOW.minusSeconds(600))
                .wifiAccessPoints(12)
                .bluetoothBeacons(3)
                .provider("beacondb")
                .build()),
        reader.networkLocation(ID));

    table.put(lookup("not_found", NOW.minusSeconds(60), NOW.plusSeconds(86_400)));
    NetworkLocation notFound = reader.networkLocation(ID).orElseThrow();
    assertEquals(NetworkLocationResult.NOT_FOUND, notFound.getResult());
    assertNull(notFound.getLatitude());
  }

  @Test
  void leavesOutExpiredAndIncompleteLookups() {
    table.put(lookup("found", NOW.minusSeconds(600), NOW));
    assertEquals(Optional.empty(), reader.networkLocation(ID), "expired, TTL not there yet");

    Map<String, AttributeValue> noPosition =
        lookup("found", NOW.minusSeconds(600), NOW.plusSeconds(60));
    noPosition.remove(LocationHistoryTable.LATITUDE);
    assertEquals(Optional.empty(), LocationHistoryReader.network(noPosition));
    for (String needed :
        List.of(
            LocationHistoryTable.RESULT,
            LocationHistoryTable.SCANNED_AT,
            LocationHistoryTable.PROVIDER)) {
      Map<String, AttributeValue> without =
          new HashMap<>(lookup("not_found", NOW, NOW.plusSeconds(60)));
      without.remove(needed);
      assertEquals(Optional.empty(), LocationHistoryReader.network(without), needed);
    }
    Map<String, AttributeValue> oddCount = lookup("not_found", NOW, NOW.plusSeconds(60));
    oddCount.put(LocationHistoryTable.WIFI_ACCESS_POINTS, AttributeValue.fromN("-1"));
    assertEquals(0, LocationHistoryReader.network(oddCount).orElseThrow().getWifiAccessPoints());
  }
}
