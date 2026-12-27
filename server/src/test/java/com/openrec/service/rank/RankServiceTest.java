package com.openrec.service.rank;

import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

public class RankServiceTest {
    private static final String URL = "http://rank:8123/model/score";
    private static final String OK = "{\"code\":0,\"status\":\"success\",\"data\":{\"x\":0.5}}";
    private final RankService service = new RankService();
    private MockRestServiceServer server;

    @Before
    public void setUp() {
        RestTemplate rest = new RestTemplate();
        server = MockRestServiceServer.bindTo(rest).build();
        ReflectionTestUtils.setField(service, "restTemplate", rest);
        ReflectionTestUtils.setField(service, "environment",
            new MockEnvironment().withProperty("RANK_HOST", "rank").withProperty("RANK_PORT", "8123"));
    }

    private Map<String, Double> score() {
        return service.score("u", List.of("x"), "item", "s", Map.of("scene", "a"),
            Map.of("x", Map.of("candidate_position", 0, "recall_score", 0.3)));
    }

    @Test
    public void compactScoringPreservesIdentityAndScores() {
        server.expect(requestTo(URL + "/static")).andExpect(jsonPath("$.candidate_contexts").isEmpty())
            .andExpect(jsonPath("$.candidate_ids[0]").value("x")).andExpect(jsonPath("$.user_id").value("u"))
            .andExpect(jsonPath("$.session_id").value("s")).andExpect(jsonPath("$.context.scene").value("a"))
            .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));
        assertEquals(Map.of("x", 0.5), score());
        server.verify();
    }

    private void fallback(HttpStatus status) {
        server.expect(requestTo(URL + "/static")).andRespond(withStatus(status));
        for (int i = 0; i < 2; i++) {
            server.expect(requestTo(URL)).andExpect(jsonPath("$.candidate_contexts.x.recall_score").value(0.3))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));
        }
        assertEquals(Map.of("x", 0.5), score());
        assertEquals(Map.of("x", 0.5), score());
        server.verify();
    }

    @Test
    public void modelSwitchRequiresFullContext() {
        fallback(HttpStatus.CONFLICT);
    }

    @Test
    public void olderEngineAcceptsOriginalRequest() {
        fallback(HttpStatus.NOT_FOUND);
    }

    @Test
    public void neverRetryUnrelatedHttpErrors() {
        server.expect(requestTo(URL + "/static")).andRespond(withStatus(HttpStatus.BAD_REQUEST));
        assertThrows(HttpClientErrorException.class, this::score);
        server.verify();
    }
}
