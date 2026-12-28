package com.openrec.config;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit4.SpringRunner;

import com.openrec.RecServer;
import com.openrec.proto.biz.push.PushCmd;
import com.openrec.proto.model.Event;
import co.elastic.clients.elasticsearch.ElasticsearchClient;
import tools.jackson.databind.ObjectMapper;

import static org.junit.Assert.*;

/** Starts the real WebFlux server without requiring external data services. */
@RunWith(SpringRunner.class)
@ActiveProfiles("standalone")
@SpringBootTest(classes = RecServer.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "serving.graph.token=" + BootRuntimeCompatibilityTest.TEST_TOKEN)
public class BootRuntimeCompatibilityTest {
    static final String TEST_TOKEN = "boot-runtime-test-token";

    @MockitoBean
    private ElasticsearchClient esClient;

    @MockitoBean
    private RedisConnectionFactory redisConnectionFactory;

    @Autowired
    private Environment environment;

    @Autowired
    private ObjectMapper mapper;

    @Test
    public void webFluxHealthRetainsThePublicEnvelope() throws Exception {
        HttpResponse<String> response = get("/health");
        assertEquals(200, response.statusCode());
        assertEquals(200, mapper.readTree(response.body()).get("code").intValue());
        assertTrue(mapper.readTree(response.body()).get("status").booleanValue());
        assertEquals("health check", mapper.readTree(response.body()).get("data").asText());
    }

    @Test
    public void openApiAndPrometheusAreAvailable() throws Exception {
        HttpResponse<String> docs = get("/v3/api-docs");
        assertEquals(200, docs.statusCode());
        assertTrue(mapper.readTree(docs.body()).get("paths").has("/api/recommend/item"));
        HttpResponse<String> metrics = get("/actuator/prometheus");
        assertEquals(200, metrics.statusCode());
        assertTrue(metrics.body().contains("jvm_memory_used_bytes"));
    }

    @Test
    public void coldServerIsLiveButNotReadyAndCannotBypassRecommendationGate() throws Exception {
        assertEquals(200, get("/health").statusCode());
        HttpResponse<String> ready = get("/ready");
        assertEquals(503, ready.statusCode());
        assertFalse(mapper.readTree(ready.body()).get("ready").booleanValue());
        String request = "{\"body\":{\"scene\":\"s\",\"userId\":\"u\",\"size\":1," + "\"params\":{\"warmup\":true}}}";
        for (String path : new String[] {"/api/recommend", "/api/recommend/item", "/api/recommend/user"}) {
            assertEquals(503, post(path, request, null).statusCode());
        }
        assertEquals(401, post("/internal/recommendation-warmup", "[]", null).statusCode());
        assertEquals(400, post("/internal/recommendation-warmup", "[]", TEST_TOKEN).statusCode());
    }

    @MockitoBean
    private com.openrec.service.redis.RedisService redis;

    @MockitoBean
    private com.openrec.service.kafka.KafkaService kafka;

    @Test
    public void eventLoginAcceptsSdkAndJavaBeanNames() throws Exception {
        assertTrue(mapper.readValue("{\"isLogin\":true}", Event.class).isLogin());
        assertTrue(mapper.readValue("{\"login\":true}", Event.class).isLogin());
        assertFalse(mapper.readValue("{\"isLogin\":false}", Event.class).isLogin());
        assertFalse(mapper.readValue("{}", Event.class).isLogin());
        if (environment.matchesProfiles("cluster")) {
            String body = """
                {"body":{"cmd":"INSERT","data":[{"userId":"u","itemId":"x","type":"click",
                "scene":"s","time":"1","isLogin":true}]}}
                """;
            assertEquals(200, post("/api/push/event", body, null).statusCode());
            org.mockito.Mockito.verify(kafka).writeEvent(org.mockito.Mockito.eq(PushCmd.INSERT),
                org.mockito.Mockito.argThat(Event::isLogin));
        }
    }

    @Test
    public void invalidPushBatchesNeverReachStorage() throws Exception {
        org.mockito.Mockito.clearInvocations(redis, kafka);
        for (String kind : java.util.List.of("user", "item", "event")) {
            String row = kind.equals("event")
                ? "{\"userId\":\"u\",\"itemId\":\"x\",\"type\":\"click\",\"scene\":\"s\",\"time\":\"1\"}"
                : "{\"id\":\"x\",\"pubTime\":\"1\",\"scene\":\"s\"}";
            assertEquals(400,
                post("/api/push/" + kind, "{\"body\":{\"cmd\":null,\"data\":[" + row + "]}}", null).statusCode());
            assertEquals(400, post("/api/push/" + kind, "{\"body\":{\"data\":[" + row + ",null]}}", null).statusCode());
        }
        assertEquals(400,
            post("/api/push/user", "{\"body\":{\"cmd\":2,\"data\":[{\"id\":\"u\"}]}}", null).statusCode());
        assertEquals(400,
            post("/api/push/user", "{\"body\":{\"cmd\":\"2\",\"data\":[{\"id\":\"u\"}]}}", null).statusCode());
        org.mockito.Mockito.verifyNoInteractions(redis, kafka);
        assertEquals(200, post("/api/push/user", "{\"body\":{\"data\":[{\"id\":\"u\"}]}}", null).statusCode());
        if (environment.matchesProfiles("cluster"))
            org.mockito.Mockito.verify(kafka).writeUser(
                org.mockito.Mockito.eq(com.openrec.proto.biz.push.PushCmd.INSERT), org.mockito.Mockito.any());
        else
            org.mockito.Mockito.verify(redis).addKvs(org.mockito.Mockito.anyMap());
    }

    private HttpResponse<String> post(String path, String body, String token) throws Exception {
        String url = "http://127.0.0.1:" + environment.getProperty("local.server.port") + path;
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null)
            builder.header("X-OpenRec-Token", token);
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    public void previewRequiresAuthorizationAndRejectsUnknownOrOversizedTables() throws Exception {
        String base = "/internal/serving-graph/recall/";
        assertEquals(401, get(base + "hot?scene=test&size=10").statusCode());
        assertEquals(400, get(base + "arbitrary?scene=test&size=10", TEST_TOKEN).statusCode());
        assertEquals(400, get(base + "new?scene=test&size=10001", TEST_TOKEN).statusCode());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return get(path, null);
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        String url = "http://127.0.0.1:" + environment.getProperty("local.server.port") + path;
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).GET();
            if (token != null)
                builder.header("X-OpenRec-Token", token);
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
