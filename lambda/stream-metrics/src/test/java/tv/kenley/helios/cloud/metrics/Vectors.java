package tv.kenley.helios.cloud.metrics;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.UnaryOperator;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;

/** The contract's stream event vectors ({@code test-vectors/stream-events-v1.json}). */
final class Vectors {
  /** The vectors' thing name. */
  static final String THING = "t-01JD5VY2K7M9Q4R6T8V0X2Z4B6";

  /** The vectors' session. */
  static final String SESSION = "01JDA0000000000000000000S1";

  /** When the rule received the vectors' messages: 2026-12-28T20:00:10.200Z. */
  static final long RECEIVED_AT = 1_798_488_010_200L;

  private Vectors() {}

  static List<ObjectNode> cases() {
    try {
      return Node.parse(
              Files.readString(Path.of(System.getProperty("helios.contract.streamEvents"))))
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
    return body(vector.expectObjectMember("message"), thing);
  }

  static String body(ObjectNode message, String topicThing) {
    return Node.printJson(
        message
            .withMember("topic_thing", topicThing)
            .withMember("received_at", Node.from(RECEIVED_AT)));
  }

  /** The first case ("srtla, two links") with its payload changed by {@code change}. */
  static String window(UnaryOperator<ObjectNode> change) {
    ObjectNode message = named("srtla, two links").expectObjectMember("message");
    return body(
        message.withMember("payload", change.apply(message.expectObjectMember("payload"))), THING);
  }

  /** The first case as window {@code seq}, starting {@code seq * 10} s after 20:00:00. */
  static String window(long seq) {
    return window(p ->
        p.withMember("seq", Node.from(seq))
            .withMember(
                "window",
                p.expectObjectMember("window")
                    .withMember(
                        "start",
                        java.time.Instant.parse("2026-12-28T20:00:00Z")
                            .plusSeconds(seq * 10)
                            .toString())));
  }
}
