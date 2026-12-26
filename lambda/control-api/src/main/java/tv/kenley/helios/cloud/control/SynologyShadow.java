package tv.kenley.helios.cloud.control;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import software.amazon.smithy.java.core.serde.document.Document;
import tv.kenley.helios.cloud.control.model.SynologySystem;

/**
 * A Synology NAS's {@code synology} shadow, from Helios's synology module, read into GetDevice's
 * {@code synology}. Its layout is in the contract's {@code SynologySystem}: {@code dsm.version},
 * {@code dsm.build}, {@code dsm.update}, {@code model}, {@code platform}, {@code read_at}. A member
 * that's missing, of the wrong type or out of range is left out rather than failing the request, as
 * in {@link StreamShadow}; without {@code dsm.version} there is nothing to return.
 *
 * @param document the whole shadow document, or {@code null} if the device has none
 */
record SynologyShadow(Document document) {
  /** The contract's {@code SynologyText}: 1 to 64 characters. */
  private static final int MAX_TEXT = 64;

  Optional<SynologySystem> system() {
    return text("dsm", "version")
        .map(version -> {
          SynologySystem.Builder system = SynologySystem.builder().dsmVersion(version);
          count("dsm", "build").ifPresent(system::dsmBuild);
          count("dsm", "update").ifPresent(system::dsmUpdate);
          text("model").ifPresent(system::model);
          text("platform").ifPresent(system::platform);
          ShadowJson.string(document, "state", "reported", "read_at")
              .flatMap(SynologyShadow::instant)
              .ifPresent(system::readAt);
          return system.build();
        });
  }

  private Optional<String> text(String... path) {
    return ShadowJson.string(document, reported(path))
        .filter(text -> !text.isEmpty() && text.length() <= MAX_TEXT);
  }

  private Optional<Integer> count(String... path) {
    return ShadowJson.whole(document, reported(path))
        .filter(value -> value >= 0 && value <= Integer.MAX_VALUE)
        .map(Long::intValue);
  }

  private static String[] reported(String... path) {
    String[] full = new String[path.length + 2];
    full[0] = "state";
    full[1] = "reported";
    System.arraycopy(path, 0, full, 2, path.length);
    return full;
  }

  private static Optional<Instant> instant(String text) {
    try {
      return Optional.of(Instant.parse(text));
    } catch (DateTimeParseException e) {
      return Optional.empty();
    }
  }
}
