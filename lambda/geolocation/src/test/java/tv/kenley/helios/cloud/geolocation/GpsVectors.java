package tv.kenley.helios.cloud.geolocation;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.UnaryOperator;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;

/**
 * The contract's gps event vectors ({@code test-vectors/gps-events-v1.json}). Every address in them
 * is made up, from the documentation range.
 */
final class GpsVectors {
  /** The vectors' thing name. */
  static final String THING = "t-01JD5VY2K7M9Q4R6T8V0X2Z4B6";

  /** When the rule received the vectors' messages: 2027-01-01T20:00:05.300Z. */
  static final long RECEIVED_AT = 1_798_833_605_300L;

  private GpsVectors() {}

  static List<ObjectNode> cases() {
    try {
      return Node.parse(Files.readString(Path.of(System.getProperty("helios.contract.gpsEvents"))))
          .expectObjectNode()
          .expectArrayMember("cases")
          .getElementsAs(ObjectNode.class);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static ObjectNode named(String name) {
    return cases().stream()
        .filter(c -> c.expectStringMember("name").getValue().equals(name))
        .findFirst()
        .orElseThrow();
  }

  /** A case's message as the rule puts it on the queue: with its topic's thing and received_at. */
  static String body(ObjectNode vector) {
    String thing = vector.expectStringMember("topic").getValue().split("/")[1];
    return Node.printJson(
        vector
            .expectObjectMember("message")
            .withMember("topic_thing", thing)
            .withMember("received_at", Node.from(RECEIVED_AT)));
  }

  /** The "wifi and bluetooth" case with its payload changed by {@code change}. */
  static String scan(UnaryOperator<ObjectNode> change) {
    ObjectNode vector = named("wifi and bluetooth");
    ObjectNode message = vector.expectObjectMember("message");
    return body(
        vector.withMember(
            "message",
            message.withMember("payload", change.apply(message.expectObjectMember("payload")))));
  }
}
