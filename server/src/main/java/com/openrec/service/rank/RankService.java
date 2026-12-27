package com.openrec.service.rank;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.google.common.collect.Maps;
import lombok.Data;
import com.google.common.collect.Lists;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.HttpClientErrorException;
import java.util.concurrent.TimeUnit;

import java.util.List;
import java.util.Map;

@Service
public class RankService {

    @Value("${rank.open:true}")
    private boolean open;

    @Value("${rank.host:127.0.0.1}")
    private String rankHost;

    @Value("${rank.port:8123}")
    private String rankPort;

    private static final String SCORE_PATH = "/model/score";
    private volatile long retryStaticAfter = System.nanoTime();

    @Autowired
    private RestTemplate restTemplate;

    @Autowired
    private Environment environment;

    public boolean isOpen() {
        return open && !environment.acceptsProfiles("standalone");
    }

    @Data
    public static class RankUserItems {

        @JsonProperty("user_id")
        private String userId;

        @JsonProperty("item_ids")
        private List<String> itemIds;

        @JsonProperty("candidate_ids")
        private List<String> candidateIds;

        @JsonProperty("target_type")
        private String targetType;

        @JsonProperty("session_id")
        private String sessionId;

        private Map<String, Object> context;

        @JsonProperty("candidate_contexts")
        private Map<String, Map<String, Object>> candidateContexts;

        public RankUserItems(String userId, List<String> itemIds) {
            this.userId = userId;
            this.itemIds = itemIds;
            this.candidateIds = itemIds;
            this.targetType = "item";
        }

        public RankUserItems(String userId, List<String> candidateIds, String targetType) {
            this.userId = userId;
            this.candidateIds = candidateIds;
            this.itemIds = "item".equals(targetType) ? candidateIds : Lists.newArrayList();
            this.targetType = targetType;
        }
    }

    @Data
    public static class RankItemScores {
        private Integer code;
        private String status;
        private String message;
        private Map<String, Double> data;
    }

    public Map<String, Double> score(String userId, List<String> itemIds) {
        return score(userId, itemIds, "item");
    }

    public Map<String, Double> score(String userId, List<String> candidateIds, String targetType) {
        return score(userId, candidateIds, targetType, "", Maps.newHashMap(), Maps.newHashMap());
    }

    public Map<String, Double> score(String userId, List<String> candidateIds, String targetType, String sessionId,
        Map<String, Object> context, Map<String, Map<String, Object>> candidateContexts) {
        // @Value on this older Spring stack does not reliably apply relaxed RANK_HOST/RANK_PORT
        // environment binding. Resolve the exact Compose keys at call time before falling back to
        // application properties; otherwise a container silently calls its own 127.0.0.1.
        String effectiveHost = environment.getProperty("RANK_HOST", rankHost);
        String effectivePort = environment.getProperty("RANK_PORT", rankPort);
        String scoreUrl = String.format("http://%s:%s%s", effectiveHost, effectivePort, SCORE_PATH);
        RankUserItems rUserItems = new RankUserItems(userId, candidateIds, targetType);
        rUserItems.setSessionId(sessionId == null ? "" : sessionId);
        rUserItems.setContext(context);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(Lists.newArrayList(MediaType.APPLICATION_JSON));
        RankItemScores rankItemScores = postScores(scoreUrl, rUserItems, candidateContexts, headers);
        if (rankItemScores == null || !Integer.valueOf(0).equals(rankItemScores.getCode())
            || (rankItemScores.getStatus() != null && !"success".equals(rankItemScores.getStatus()))) {
            throw new IllegalStateException(
                "rank-engine failure, code=" + (rankItemScores == null ? "missing" : rankItemScores.getCode()));
        }
        Map<String, Double> scores = rankItemScores.getData();
        for (String id : candidateIds) {
            Double score = scores == null ? null : scores.get(id);
            if (score == null || !Double.isFinite(score))
                throw new IllegalStateException("rank-engine returned an incomplete or non-finite score batch");
        }
        return scores;
    }

    private RankItemScores postScores(String url, RankUserItems request, Map<String, Map<String, Object>> contexts,
        HttpHeaders headers) {
        // Only the dedicated endpoint can guarantee that the active runtime does not need these features.
        // Recheck on every compact call, including the first request following a model switch.
        if (contexts != null && !contexts.isEmpty() && System.nanoTime() - retryStaticAfter >= 0) {
            request.setCandidateContexts(Map.of());
            try {
                return restTemplate.postForObject(url + "/static", new HttpEntity<>(request, headers),
                    RankItemScores.class);
            } catch (HttpClientErrorException e) {
                int status = e.getStatusCode().value();
                if (status != 404 && status != 409) {
                    throw e;
                }
                // An older server or a dynamic model needs the full request. Avoid probing it on every call.
                retryStaticAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            }
        }
        request.setCandidateContexts(contexts);
        return restTemplate.postForObject(url, new HttpEntity<>(request, headers), RankItemScores.class);
    }
}
