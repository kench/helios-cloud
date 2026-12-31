package tv.kenley.helios.cloud.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tv.kenley.helios.cloud.common.RestJson;

class ControlApiHandlerTest {
  @Test
  void passesTheRequestAndItsQueryToTheApi() {
    ControlApi api = mock(ControlApi.class);
    when(api.handle(any(), any())).thenReturn(new RestJson.Response(200, Map.of(), "{}"));
    Context context = mock(Context.class);
    when(context.getAwsRequestId()).thenReturn("req-1");
    APIGatewayProxyRequestEvent event =
        new APIGatewayProxyRequestEvent()
            .withHttpMethod("GET")
            .withPath("/v1/control/devices")
            .withQueryStringParameters(Map.of("maxResults", "5"));
    assertEquals(200, new ControlApiHandler(api).handleRequest(event, context).getStatusCode());
    verify(api).handle(any(), eq(Map.of("maxResults", "5")));

    APIGatewayProxyRequestEvent noQuery =
        new APIGatewayProxyRequestEvent().withHttpMethod("GET").withPath("/v1/control/devices");
    new ControlApiHandler(api).handleRequest(noQuery, context);
    verify(api).handle(any(), eq(Map.of()));
  }

  @Test
  void readsItsEnvironment() {
    assertEquals(
        URI.create("https://example-ats.iot.us-west-2.amazonaws.com"),
        ControlApiHandler.iotEndpoint(
            Map.of("IOT_DATA_ENDPOINT", "example-ats.iot.us-west-2.amazonaws.com")));
    assertThrows(IllegalArgumentException.class, () -> ControlApiHandler.iotEndpoint(Map.of()));
    assertThrows(
        IllegalArgumentException.class,
        () -> ControlApiHandler.required(Map.of("DEVICES_TABLE", " "), "DEVICES_TABLE"));
  }

  @Test
  void readsTeamAccessFromItsEnvironment() {
    String admin = TeamAccessTest.ADMIN;
    TeamAccess off = ControlApiHandler.teamAccess(Map.of());
    assertEquals(TeamAccess.Mode.OFF, off.mode());
    assertFalse(off.decide(List.of(admin), Map.of(), TeamAccess.Level.READ).allowed());

    TeamAccess on =
        ControlApiHandler.teamAccess(Map.of("TEAM_ACCESS_MODE", "on", "ADMIN_TEAM_ID", admin));
    assertEquals(TeamAccess.Mode.ON, on.mode());
    assertTrue(on.decide(List.of(admin), Map.of(), TeamAccess.Level.WRITE).allowed());

    // A malformed admin team is ignored, not fatal; an unknown mode is.
    TeamAccess noAdmin =
        ControlApiHandler.teamAccess(
            Map.of("TEAM_ACCESS_MODE", "log", "ADMIN_TEAM_ID", "Kenley Workspace"));
    assertEquals(TeamAccess.Mode.LOG, noAdmin.mode());
    assertFalse(noAdmin.decide(List.of(admin), Map.of(), TeamAccess.Level.READ).allowed());
    assertEquals(
        TeamAccess.Mode.OFF,
        ControlApiHandler.teamAccess(Map.of("TEAM_ACCESS_MODE", " ", "ADMIN_TEAM_ID", " ")).mode());
    assertThrows(
        IllegalArgumentException.class,
        () -> ControlApiHandler.teamAccess(Map.of("TEAM_ACCESS_MODE", "enforce")));
  }
}
