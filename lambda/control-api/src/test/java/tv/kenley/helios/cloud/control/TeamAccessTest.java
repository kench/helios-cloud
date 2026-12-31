package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class TeamAccessTest {
  /** Made-up team IDs (version 7, and a version 4 one). */
  static final String ADMIN = "01900000-0000-7000-8000-00000000000a";

  static final String CREW = "01900000-0000-7000-8000-00000000000c";
  static final String GUESTS = "3f2b8c1e-5d4a-4b6f-9e7d-000000000001";

  static String scope(String team) {
    return TeamAccess.TEAM_SCOPE_PREFIX + team;
  }

  @Test
  void parsesModes() {
    assertEquals(TeamAccess.Mode.OFF, TeamAccess.Mode.parse("off"));
    assertEquals(TeamAccess.Mode.LOG, TeamAccess.Mode.parse("log"));
    assertEquals(TeamAccess.Mode.ON, TeamAccess.Mode.parse("on"));
    assertThrows(IllegalArgumentException.class, () -> TeamAccess.Mode.parse("ON"));
  }

  @Test
  void readsOnlyWellFormedTeamScopes() {
    assertEquals(
        List.of(CREW, GUESTS),
        TeamAccess.teams(
            List.of(
                "https://helios-control.services.kenley.tv/read",
                scope(GUESTS),
                scope(CREW),
                scope(CREW),
                // Not ours, not a UUID, not lowercase, a UUID version we don't make, a suffix.
                "https://example.com/team/" + ADMIN,
                scope("crew"),
                scope(ADMIN.toUpperCase()),
                scope("01900000-0000-1000-8000-00000000000a"),
                scope(ADMIN + "/write"))));
    assertEquals(List.of(), TeamAccess.teams(List.of()));
  }

  @Test
  void writeImpliesRead() {
    TeamAccess access = new TeamAccess(TeamAccess.Mode.ON, ADMIN);
    Map<String, String> device = Map.of(CREW, "write", GUESTS, "read");

    assertEquals(
        new TeamAccess.Decision(true, List.of(CREW, GUESTS)),
        access.decide(List.of(CREW, GUESTS), device, TeamAccess.Level.READ));
    assertEquals(
        new TeamAccess.Decision(true, List.of(CREW)),
        access.decide(List.of(CREW, GUESTS), device, TeamAccess.Level.WRITE));
    assertEquals(
        new TeamAccess.Decision(false, List.of()),
        access.decide(List.of(GUESTS), device, TeamAccess.Level.WRITE));
  }

  @Test
  void theAdminTeamMayUseEveryDevice() {
    TeamAccess access = new TeamAccess(TeamAccess.Mode.ON, ADMIN);
    assertEquals(
        new TeamAccess.Decision(true, List.of(ADMIN)),
        access.decide(List.of(ADMIN), Map.of(), TeamAccess.Level.WRITE));
    assertFalse(
        new TeamAccess(TeamAccess.Mode.ON, null)
            .decide(List.of(ADMIN), Map.of(), TeamAccess.Level.READ)
            .allowed());
  }

  @Test
  void unknownLevelsAndOtherTeamsGrantNothing() {
    TeamAccess access = new TeamAccess(TeamAccess.Mode.ON, ADMIN);
    assertFalse(
        access.decide(List.of(CREW), Map.of(CREW, "admin"), TeamAccess.Level.READ).allowed());
    assertFalse(
        access.decide(List.of(CREW), Map.of(GUESTS, "write"), TeamAccess.Level.READ).allowed());
    assertFalse(access.decide(List.of(), Map.of(CREW, "write"), TeamAccess.Level.READ).allowed());
  }

  @Test
  void listsHideDevicesOnlyWhenEnforced() {
    Map<String, String> device = Map.of(CREW, "read");
    assertTrue(new TeamAccess(TeamAccess.Mode.ON, ADMIN).visible(List.of(CREW), device));
    assertFalse(new TeamAccess(TeamAccess.Mode.ON, ADMIN).visible(List.of(GUESTS), device));
    assertTrue(new TeamAccess(TeamAccess.Mode.LOG, ADMIN).visible(List.of(GUESTS), device));
    assertTrue(new TeamAccess(TeamAccess.Mode.OFF, ADMIN).visible(List.of(GUESTS), device));
  }

  @Test
  void refusesAnAdminTeamThatIsntTeamId() {
    assertThrows(
        IllegalArgumentException.class, () -> new TeamAccess(TeamAccess.Mode.ON, "Workspace"));
    assertTrue(TeamAccess.isTeamId(GUESTS));
    assertFalse(TeamAccess.isTeamId(null));
  }
}
