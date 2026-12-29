package tv.kenley.helios.cloud.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;

class MetricsEventTest {
  static Stream<Arguments> eachCase() {
    return Vectors.cases().stream()
        .map(c -> Arguments.of(c.expectStringMember("name").getValue(), c));
  }

  @Test
  void hasCases() {
    assertFalse(Vectors.cases().isEmpty(), "the contract's stream event vectors are missing");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("eachCase")
  void acceptsValidCasesAndRefusesInvalidOnes(String name, ObjectNode vector) {
    String body = Vectors.body(vector);
    if (vector.expectBooleanMember("valid").getValue()) {
      MetricsEvent event = MetricsEvent.parse(body);
      assertEquals(Vectors.THING, event.thing());
      assertEquals(Instant.ofEpochMilli(Vectors.RECEIVED_AT), event.receivedAt());
      assertEquals(Vectors.SESSION, event.event().getSessionId());
    } else {
      assertThrows(MetricsEvent.InvalidEventException.class, () -> MetricsEvent.parse(body));
    }
  }

  @Test
  void ignoresUnknownMembersAndDoesNotStoreThem() {
    MetricsEvent event = MetricsEvent.parse(Vectors.window(p -> p.withMember("future", "x")));

    assertFalse(event.payloadJson().contains("future"), event.payloadJson());
    assertTrue(event.payloadJson().contains("\"session_id\":\"" + Vectors.SESSION + "\""));
    assertTrue(event.payloadJson().contains("\"start\":\"2026-12-28T20:00:00Z\""));
  }

  @Test
  void acceptsUnknownEnvelopeMembersAndNullCorrelationIds() {
    // Helios's envelope has correlation_id on every message: null on an event (helios#151).
    ObjectNode message = Vectors.named("srtla, two links").expectObjectMember("message");
    for (ObjectNode changed :
        new ObjectNode[] {
          message.withMember("correlation_id", Node.nullNode()),
          message.withMember("future", Node.from("x")),
        }) {
      assertEquals(42, MetricsEvent.parse(Vectors.body(changed, Vectors.THING)).event().getSeq());
    }
    // A command's ID belongs on a response, never on an event.
    String withId = Vectors.body(message.withMember("correlation_id", "c-1"), Vectors.THING);
    assertThrows(MetricsEvent.InvalidEventException.class, () -> MetricsEvent.parse(withId));
  }

  @Test
  void acceptsTheDestinationOutputAndUnknownOutputAndLinkMembers() {
    MetricsEvent event =
        MetricsEvent.parse(
            Vectors.window(p -> {
              ObjectNode output = p.expectObjectMember("output");
              ObjectNode link =
                  output.expectArrayMember("links").get(0).orElseThrow().expectObjectNode();
              return p.withMember(
                  "output",
                  output
                      .withMember("id", "destination")
                      .withMember("future", 1)
                      .withMember("links", Node.arrayNode(link.withMember("future", true))));
            }));

    assertEquals("destination", event.event().getOutput().getId());
    assertFalse(event.payloadJson().contains("future"), event.payloadJson());
  }

  @Test
  void refusesWhatIsntAnEvent() {
    for (String body :
        new String[] {
          "",
          "[]",
          "{}",
          "{\"topic_thing\":\"" + Vectors.THING + "\"}",
          "{\"topic_thing\":\"bad thing\",\"received_at\":1}",
        }) {
      assertThrows(MetricsEvent.InvalidEventException.class, () -> MetricsEvent.parse(body), body);
    }
  }

  @Test
  void refusesBadEnvelopes() {
    ObjectNode message = Vectors.named("srtla, two links").expectObjectMember("message");
    for (ObjectNode changed :
        new ObjectNode[] {
          message.withMember("id", "nope"),
          message.withMember("ts", "yesterday"),
          message.withMember("type", "stream.stats"),
          message.withoutMember("payload"),
          message.withMember("payload", "x"),
        }) {
      String body = Vectors.body(changed, Vectors.THING);
      assertThrows(MetricsEvent.InvalidEventException.class, () -> MetricsEvent.parse(body));
    }
  }

  @Test
  void refusesRangesOutOfOrder() {
    for (String member : new String[] {"source_kbps", "encoder"}) {
      String body =
          Vectors.window(p ->
              member.equals("source_kbps")
                  ? p.withMember("source_kbps", range(3, 2, 4))
                  : p.withMember(
                      "encoder",
                      p.expectObjectMember("encoder").withMember("fps", range(30, 31, 30))));
      assertThrows(MetricsEvent.InvalidEventException.class, () -> MetricsEvent.parse(body));
    }
    String activeLinks =
        Vectors.window(p ->
            p.withMember(
                "output",
                p.expectObjectMember("output")
                    .withMember(
                        "active_links",
                        Node.objectNode().withMember("min", 3).withMember("max", 2))));
    assertThrows(MetricsEvent.InvalidEventException.class, () -> MetricsEvent.parse(activeLinks));
  }

  private static ObjectNode range(double min, double avg, double max) {
    return Node.objectNode()
        .withMember("min", Node.from(min))
        .withMember("avg", Node.from(avg))
        .withMember("max", Node.from(max));
  }
}
