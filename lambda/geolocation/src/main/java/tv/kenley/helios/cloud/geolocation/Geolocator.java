package tv.kenley.helios.cloud.geolocation;

import tv.kenley.helios.cloud.events.model.NetworkScanInput;

/**
 * A provider that places a device from its Wi-Fi and Bluetooth scan (LLD 18, section 5.2). Behind
 * an interface so another provider can be added later; BeaconDB is the one in use (owner,
 * 2027-01-01).
 */
interface Geolocator {
  /** What the provider said. */
  sealed interface Answer permits Found, NotFound {}

  /**
   * The provider placed the device.
   *
   * @param latitude degrees north
   * @param longitude degrees east
   * @param accuracyM the accuracy radius, metres
   */
  record Found(double latitude, double longitude, double accuracyM) implements Answer {}

  /**
   * The provider couldn't place the device from this scan.
   *
   * @param reason why, for the log (never an address)
   */
  record NotFound(String reason) implements Answer {}

  /** A failure a retry can fix: the provider is down, slow, or asks us to slow down. */
  final class UnavailableException extends RuntimeException {
    UnavailableException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** The provider's name, as stored and returned (for example {@code beacondb}). */
  String name();

  /**
   * Looks {@code scan} up, with no fallback to the caller's IP address.
   *
   * @throws UnavailableException if the provider can't answer now
   */
  Answer locate(NetworkScanInput scan);
}
