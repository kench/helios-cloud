package tv.kenley.helios.cloud.control;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Which devices a token's caller may use (Helios LLD 16, section 9). The identity provider puts the
 * caller's teams in the access token as scopes ({@code
 * https://helios-control.services.kenley.tv/team/<team ID>}); each device record's {@code access}
 * map gives teams {@code read} or {@code write}, and {@code write} implies {@code read}. The admin
 * team may use every device, so one without assignments is never orphaned. Requests without a token
 * (IAM-signed) aren't checked.
 *
 * <p>{@link Mode#LOG} decides and reports, but lets every request through, so the audit log shows
 * what enforcement would refuse before it's turned on.
 */
final class TeamAccess {
  /** The prefix of a team scope: the Control API's audience, then {@code /team/}. */
  static final String TEAM_SCOPE_PREFIX = "https://helios-control.services.kenley.tv/team/";

  /** A team ID: a lowercase UUID, version 7 or 4 (the contract's TeamId). */
  private static final Pattern TEAM_ID =
      Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[47][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");

  /** Whether decisions are made, and whether they're enforced. */
  enum Mode {
    /** No decisions: every token caller may use every device, as before teams. */
    OFF,
    /** Decisions are made and logged, but not enforced. */
    LOG,
    /** Decisions are enforced. */
    ON;

    /** The mode named {@code name} ({@code off}, {@code log} or {@code on}). */
    static Mode parse(String name) {
      return switch (name) {
        case "off" -> OFF;
        case "log" -> LOG;
        case "on" -> ON;
        default -> throw new IllegalArgumentException("Unknown team access mode " + name);
      };
    }
  }

  /** What a request needs on its device. */
  enum Level {
    READ,
    WRITE
  }

  /**
   * One decision: whether it allows the request, and the caller's teams that granted it (all that
   * have the level, sorted), empty when none did.
   */
  record Decision(boolean allowed, List<String> grantedBy) {}

  private final Mode mode;
  private final String adminTeam;

  /**
   * Team access in {@code mode}, with {@code adminTeam} as the admin team.
   *
   * @param mode the mode
   * @param adminTeam the admin team's ID, or {@code null} for none
   */
  TeamAccess(Mode mode, String adminTeam) {
    if (adminTeam != null && !isTeamId(adminTeam)) {
      throw new IllegalArgumentException("The admin team must be a team ID");
    }
    this.mode = mode;
    this.adminTeam = adminTeam;
  }

  Mode mode() {
    return mode;
  }

  /** Whether {@code text} is a team ID. */
  static boolean isTeamId(String text) {
    return text != null && TEAM_ID.matcher(text).matches();
  }

  /**
   * The teams in {@code scopes}: those with the exact prefix and a valid ID, sorted. Every other
   * scope is ignored.
   */
  static List<String> teams(List<String> scopes) {
    TreeSet<String> teams = new TreeSet<>();
    for (String scope : scopes) {
      if (scope.startsWith(TEAM_SCOPE_PREFIX)) {
        String team = scope.substring(TEAM_SCOPE_PREFIX.length());
        if (isTeamId(team)) {
          teams.add(team);
        }
      }
    }
    return List.copyOf(teams);
  }

  /**
   * Whether {@code teams} may use a device with {@code access} (team ID to {@code read} or {@code
   * write}; levels this version doesn't know count for nothing) at {@code level}.
   */
  Decision decide(List<String> teams, Map<String, String> access, Level level) {
    List<String> granted = new ArrayList<>();
    for (String team : teams) {
      if (team.equals(adminTeam) || grants(access.get(team), level)) {
        granted.add(team);
      }
    }
    return new Decision(!granted.isEmpty(), List.copyOf(granted));
  }

  private static boolean grants(String held, Level level) {
    return "write".equals(held) || ("read".equals(held) && level == Level.READ);
  }

  /**
   * Whether the caller with {@code teams} may see the device with {@code access} in a list: always
   * when decisions aren't enforced.
   */
  boolean visible(List<String> teams, Map<String, String> access) {
    return mode != Mode.ON || decide(teams, access, Level.READ).allowed();
  }
}
