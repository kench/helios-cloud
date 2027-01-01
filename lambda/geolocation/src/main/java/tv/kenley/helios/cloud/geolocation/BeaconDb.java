package tv.kenley.helios.cloud.geolocation;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.json.JsonCodec;
import tv.kenley.helios.cloud.events.model.BluetoothBeacon;
import tv.kenley.helios.cloud.events.model.NetworkScanInput;
import tv.kenley.helios.cloud.events.model.WifiAccessPoint;

/**
 * BeaconDB's geolocate API (https://beacondb.net), the Ichnaea one: {@code POST /v1/geolocate} with
 * the access points and beacons, answered 200 with {@code {location: {lat, lng}, accuracy}} or 404
 * {@code notFound}. Every fallback is off ({@code considerIp}, {@code ipf}, {@code lacf}): a guess
 * from AWS's address would be wrong, and one from a cell tower isn't asked for.
 *
 * <p>Requests carry a generic User-Agent naming the project, with no contact details. Nothing is
 * ever submitted to BeaconDB's map.
 */
final class BeaconDb implements Geolocator {
  /** BeaconDB's geolocate endpoint. */
  static final URI ENDPOINT = URI.create("https://api.beacondb.net/v1/geolocate");

  static final String USER_AGENT = "helios-cloud (+https://github.com/kench/helios-cloud)";

  static final Duration TIMEOUT = Duration.ofSeconds(10);

  private static final JsonCodec CODEC = JsonCodec.builder().build();

  /** One HTTP exchange: injectable so tests don't call BeaconDB. */
  interface Transport {
    /** Posts {@code body} (JSON) to {@code uri}. */
    Reply post(URI uri, String body) throws IOException, InterruptedException;
  }

  /** An HTTP answer. */
  record Reply(int status, String body) {}

  private final URI endpoint;
  private final Transport transport;

  BeaconDb(URI endpoint, Transport transport) {
    this.endpoint = endpoint;
    this.transport = transport;
  }

  /** BeaconDB at {@code endpoint}, over the JDK's HTTP client. */
  static BeaconDb over(URI endpoint) {
    HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    return new BeaconDb(
        endpoint,
        (uri, body) -> {
          HttpResponse<String> response =
              client.send(
                  HttpRequest.newBuilder(uri)
                      .timeout(TIMEOUT)
                      .header("Content-Type", "application/json")
                      .header("User-Agent", USER_AGENT)
                      .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                      .build(),
                  HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
          return new Reply(response.statusCode(), response.body());
        });
  }

  @Override
  public String name() {
    return "beacondb";
  }

  @Override
  public Answer locate(NetworkScanInput scan) {
    Reply reply;
    try {
      reply = transport.post(endpoint, request(scan));
    } catch (IOException e) {
      throw new UnavailableException("BeaconDB didn't answer: " + e.getClass().getSimpleName(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new UnavailableException("interrupted", e);
    }
    return switch (reply.status()) {
      case 200 -> found(reply.body());
      case 404 -> new NotFound("BeaconDB knows none of them");
      // Ichnaea answers 400 for a request it won't use (too few networks, for one): retrying
      // the same scan can't help.
      case 400 -> new NotFound("BeaconDB refused the request (400)");
      default -> throw new UnavailableException("BeaconDB answered " + reply.status(), null);
    };
  }

  /** The request body: Ichnaea's field names, with every fallback off. */
  static String request(NetworkScanInput scan) {
    List<Document> wifi = new ArrayList<>();
    for (WifiAccessPoint point : scan.getWifi()) {
      Map<String, Document> entry = new LinkedHashMap<>();
      entry.put("macAddress", Document.of(point.getBssid()));
      entry.put("signalStrength", Document.of(point.getSignalDbm()));
      if (point.getFrequencyMhz() != null) {
        entry.put("frequency", Document.of(point.getFrequencyMhz()));
      }
      if (point.getChannel() != null) {
        entry.put("channel", Document.of(point.getChannel()));
      }
      wifi.add(Document.of(entry));
    }
    List<Document> bluetooth = new ArrayList<>();
    for (BluetoothBeacon beacon : scan.getBluetooth()) {
      Map<String, Document> entry = new LinkedHashMap<>();
      entry.put("macAddress", Document.of(beacon.getAddress()));
      entry.put("signalStrength", Document.of(beacon.getSignalDbm()));
      bluetooth.add(Document.of(entry));
    }
    Map<String, Document> body = new LinkedHashMap<>();
    body.put("considerIp", Document.of(false));
    body.put("wifiAccessPoints", Document.of(wifi));
    body.put("bluetoothBeacons", Document.of(bluetooth));
    body.put(
        "fallbacks", Document.of(Map.of("lacf", Document.of(false), "ipf", Document.of(false))));
    return CODEC.serializeToString(Document.of(body));
  }

  /** A 200's position; an answer that doesn't hold one is a failure worth a retry. */
  private static Answer found(String body) {
    try {
      Map<String, Document> answer =
          CODEC
              .createDeserializer(body.getBytes(StandardCharsets.UTF_8))
              .readDocument()
              .asStringMap();
      Map<String, Document> location = answer.get("location").asStringMap();
      double latitude = number(location.get("lat"));
      double longitude = number(location.get("lng"));
      double accuracy = number(answer.get("accuracy"));
      if (latitude < -90 || latitude > 90 || longitude < -180 || longitude > 180 || accuracy < 0) {
        throw new IllegalArgumentException("out of range");
      }
      return new Found(latitude, longitude, accuracy);
    } catch (RuntimeException e) {
      throw new UnavailableException("BeaconDB's answer has no position", e);
    }
  }

  private static double number(Document value) {
    double number =
        switch (value.type()) {
          case BYTE, SHORT, INTEGER, LONG, FLOAT, DOUBLE, BIG_INTEGER, BIG_DECIMAL ->
              value.asNumber().doubleValue();
          default -> throw new IllegalArgumentException("not a number: " + value.type());
        };
    if (!Double.isFinite(number)) {
      throw new IllegalArgumentException("not finite");
    }
    return number;
  }
}
