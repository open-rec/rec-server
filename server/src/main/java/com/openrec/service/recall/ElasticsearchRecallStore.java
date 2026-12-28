package com.openrec.service.recall;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import com.openrec.proto.model.ScoreResult;
import com.openrec.service.es.EsService;
import com.openrec.util.JsonUtil;

import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.json.JsonData;
import lombok.extern.slf4j.Slf4j;

/** Reads versioned offline recall tables through stable per-algorithm Elasticsearch aliases. */
@Slf4j
@Service
public class ElasticsearchRecallStore implements RecallStore {

    private static final String EMBEDDING_INDEX_FORMAT = "%s-%s-index";
    private static final String EMBEDDING_VECTORS_QUERY =
        "{\"query\":{\"constant_score\":{\"filter\":{" + "\"terms\":{\"id\":%s}}}}}}";
    // The id keyword has doc values. Reading _source would inflate the entire vector for each hit.
    private static final String EMBEDDING_RECALL_QUERY =
        "{\"_source\":false,\"docvalue_fields\":[\"id\"],\"knn\":{\"field\":\"vector\","
            + "\"query_vector\":%s,\"k\":%d,\"num_candidates\":%d},\"size\":%d}";

    @Autowired
    private EsService esService;

    @Autowired(required = false)
    private ClusterNewItems clusterNewItems;

    @Value("${recall.elasticsearch.index-prefix:openrec-recall}")
    private String indexPrefix;

    @Value("${recall.elasticsearch.alias-suffix:active}")
    private String aliasSuffix;

    @Value("${recall.elasticsearch.max-i2i-hits:10000}")
    private int maxI2iHits;

    @Override
    public List<ScoreResult> hot(String tableName, String scene, int size) {
        String query = String.format(
            "{\"query\":{\"term\":{\"scene\":%s}}," + "\"sort\":[{\"score\":\"desc\"},{\"item\":\"asc\"}],\"size\":%d}",
            JsonUtil.objToJson(scene), size);
        return scoredItems(search(tableName, query, "1000ms"), false);
    }

    @Override
    public List<ScoreResult> newest(String tableName, String scene, long startTime, long endTime, int size) {
        if (size <= 0 || endTime < startTime) {
            return List.of();
        }
        if (clusterNewItems != null && "new".equals(tableName)) {
            try {
                return clusterNewItems.newest(alias(tableName), scene, startTime, endTime, size);
            } catch (IOException error) {
                throw new IllegalStateException("Elasticsearch new item recall failed", error);
            }
        }
        String query = "new".equals(tableName) ? recentQuery(scene, startTime, endTime, size, null) : """
            {"query":{"bool":{"filter":[{"term":{"scene":%s}},{"range":{"publish_time":{"gte":%d,"lte":%d}}}]}},
             "sort":[{"score":"desc"},{"item":"asc"}],"size":%d}
            """.formatted(JsonUtil.objToJson(scene), startTime, endTime, size);
        var response = search(tableName, query, "1000ms");
        if (response.timedOut() || response.shards().failed().intValue() != 0) {
            throw new IllegalStateException("Incomplete new item index response");
        }
        return scoredItems(response, false);
    }

    static String recentQuery(String scene, long start, long end, int size, RecallDocument after) {
        String cursor = after == null ? ""
            : ",\"search_after\":" + JsonUtil.objToJson(List.of(after.getPublishTime(), after.getItem()));
        // Older snapshots have no expiry. Zero also means there is no expiry.
        return """
            {"_source":{"includes":["item","score","publish_time"]},
             "query":{"bool":{"filter":[{"term":{"scene":%s}},{"range":{"publish_time":{"gte":%d,"lte":%d}}}],
             "must_not":[{"range":{"expire_time":{"gt":0,"lte":%d}}}]}},
             "sort":[{"publish_time":"desc"},{"item":"asc"}],"size":%d%s}
            """.formatted(JsonUtil.objToJson(scene), start, end, end, size, cursor);
    }

    @Override
    public List<ScoreResult> hotUsers(String tableName, String scene, int size) {
        String query = String.format(
            "{\"query\":{\"term\":{\"scene\":%s}}," + "\"sort\":[{\"score\":\"desc\"},{\"user\":\"asc\"}],\"size\":%d}",
            JsonUtil.objToJson(scene), size);
        return scoredUsers(search(tableName, query, "1000ms"));
    }

    @Override
    public List<ScoreResult> newestUsers(String tableName, String scene, long startTime, long endTime, int size) {
        String query = String.format(
            "{\"query\":{\"bool\":{\"filter\":["
                + "{\"term\":{\"scene\":%s}},{\"range\":{\"publish_time\":{\"gte\":%d,\"lte\":%d}}}]}},"
                + "\"sort\":[{\"score\":\"desc\"},{\"user\":\"asc\"}],\"size\":%d}",
            JsonUtil.objToJson(scene), startTime, endTime, size);
        return scoredUsers(search(tableName, query, "1000ms"));
    }

    @Override
    public List<ScoreResult> i2i(String tableName, String scene, List<String> triggerItems, int size) {
        if (triggerItems == null || triggerItems.isEmpty()) {
            return Collections.emptyList();
        }
        String query = String.format(
            "{\"query\":{\"bool\":{\"filter\":["
                + "{\"term\":{\"scene\":%s}},{\"terms\":{\"left_item\":%s}}]}},\"size\":%d}",
            JsonUtil.objToJson(scene), JsonUtil.objToJson(triggerItems), maxI2iHits);
        List<ScoreResult> edges = scoredItems(search(tableName, query, "1000ms"), true);
        Map<String, Double> merged = new LinkedHashMap<>();
        for (ScoreResult edge : edges) {
            merged.merge(edge.getId(), edge.getScore(), Double::sum);
        }
        return merged.entrySet().stream().map(entry -> new ScoreResult(entry.getKey(), entry.getValue()))
            .sorted(Comparator.comparingDouble(ScoreResult::getScore).reversed().thenComparing(ScoreResult::getId))
            .limit(size).collect(Collectors.toList());
    }

    @Override
    public List<ScoreResult> u2i(String tableName, String scene, String userId, int size) {
        if (userId == null || userId.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String query = String.format(
            "{\"query\":{\"bool\":{\"filter\":[" + "{\"term\":{\"scene\":%s}},{\"term\":{\"user\":%s}}]}},"
                + "\"sort\":[{\"score\":\"desc\"},{\"item\":\"asc\"}],\"size\":%d}",
            JsonUtil.objToJson(scene), JsonUtil.objToJson(userId), size);
        return scoredItems(search(tableName, query, "1000ms"), false);
    }

    @Override
    public List<ScoreResult> u2u(String tableName, String scene, String userId, int size) {
        if (userId == null || userId.trim().isEmpty())
            return Collections.emptyList();
        String query = String.format(
            "{\"query\":{\"bool\":{\"filter\":[" + "{\"term\":{\"scene\":%s}},{\"term\":{\"left_user\":%s}}]}},"
                + "\"sort\":[{\"score\":\"desc\"},{\"right_user\":\"asc\"}],\"size\":%d}",
            JsonUtil.objToJson(scene), JsonUtil.objToJson(userId), size);
        SearchResponse<RecallDocument> response = search(tableName, query, "1000ms");
        if (response == null || response.hits() == null)
            return Collections.emptyList();
        return response.hits().hits().stream()
            .filter(hit -> hit.source() != null && hit.source().getRightUser() != null)
            .map(hit -> new ScoreResult(hit.source().getRightUser(),
                hit.source().getScore() == null ? (hit.score() == null ? 0d : hit.score()) : hit.source().getScore()))
            .collect(Collectors.toList());
    }

    @Override
    public List<ScoreResult> embedding(String tableName, String scene, List<String> triggerItems, int size,
        long timeoutMillis) {
        if (triggerItems == null || triggerItems.isEmpty()) {
            return Collections.emptyList();
        }
        String index = String.format(EMBEDDING_INDEX_FORMAT, scene, tableName);
        String timeout = timeoutMillis + "ms";
        try {
            SearchResponse<RecallDocument> vectorsResponse =
                esService.search(index, String.format(EMBEDDING_VECTORS_QUERY, JsonUtil.objToJson(triggerItems)),
                    RecallDocument.class, timeout);
            List<List<Double>> vectors = vectorsResponse.hits().hits().stream()
                .filter(hit -> hit.source() != null && hit.source().getVector() != null)
                .map(hit -> hit.source().getVector()).collect(Collectors.toList());
            if (CollectionUtils.isEmpty(vectors)) {
                return Collections.emptyList();
            }
            SearchResponse<RecallDocument> recallResponse =
                esService.search(index, embeddingQuery(average(vectors), size), RecallDocument.class, timeout);
            return embeddingResults(recallResponse);
        } catch (Exception e) {
            log.error("Elasticsearch embedding recall failed: {}", ExceptionUtils.getStackTrace(e));
            return Collections.emptyList();
        }
    }

    @Override
    public List<ScoreResult> queryEmbedding(String tableName, List<Double> queryVector, int size, long timeoutMillis) {
        if (!validVector(queryVector) || size <= 0) {
            return Collections.emptyList();
        }
        String index = tableName + "-index";
        try {
            return embeddingResults(
                esService.search(index, embeddingQuery(queryVector, size), RecallDocument.class, timeoutMillis + "ms"));
        } catch (Exception e) {
            log.error("Elasticsearch query embedding recall failed: {}", ExceptionUtils.getStackTrace(e));
            return Collections.emptyList();
        }
    }

    @Override
    public List<ScoreResult> textSearch(String tableName, String scene, String query, String textField,
        String minimumShouldMatch, String entityField, int size, long timeoutMillis) {
        if (query == null || query.trim().isEmpty() || size <= 0 || !validField(textField)
            || !("item".equals(entityField) || "user".equals(entityField))) {
            return Collections.emptyList();
        }
        String match = "{\"match\":{" + JsonUtil.objToJson(textField) + ":{" + "\"query\":" + JsonUtil.objToJson(query)
            + (minimumShouldMatch == null || minimumShouldMatch.trim().isEmpty() ? ""
                : ",\"minimum_should_match\":" + JsonUtil.objToJson(minimumShouldMatch))
            + "}}}";
        String body = "{\"query\":{\"bool\":{\"filter\":[{\"term\":{\"scene\":" + JsonUtil.objToJson(scene)
            + "}}],\"must\":[" + match + "]}},\"size\":" + size + "}";
        try {
            SearchResponse<RecallDocument> response = search(tableName, body, timeoutMillis + "ms");
            return "user".equals(entityField) ? scoredUsers(response) : scoredItems(response, false);
        } catch (Exception e) {
            log.error("Elasticsearch text search recall failed: {}", ExceptionUtils.getStackTrace(e));
            return Collections.emptyList();
        }
    }

    private static boolean validField(String field) {
        return field != null && field.matches("[A-Za-z_][A-Za-z0-9_.]*");
    }

    private static String embeddingQuery(List<Double> vector, int size) {
        int candidates = Math.max(size, Math.min(10000, size * 2));
        return String.format(EMBEDDING_RECALL_QUERY, JsonUtil.objToJson(vector), size, candidates, size);
    }

    private static boolean validVector(List<Double> vector) {
        return vector != null && !vector.isEmpty()
            && vector.stream().allMatch(value -> value != null && Double.isFinite(value));
    }

    private static List<ScoreResult> embeddingResults(SearchResponse<RecallDocument> response) {
        if (response == null || response.hits() == null) {
            return Collections.emptyList();
        }
        List<ScoreResult> results = new ArrayList<>(response.hits().hits().size());
        for (var hit : response.hits().hits()) {
            JsonData field = hit.fields().get("id");
            if (field == null) {
                continue;
            }
            var ids = field.toJson().asJsonArray();
            if (!ids.isEmpty()) {
                results.add(new ScoreResult(ids.getString(0), hit.score() == null ? 0d : hit.score()));
            }
        }
        return results;
    }

    static List<Double> average(List<List<Double>> vectors) {
        int dimension = vectors.get(0).size();
        List<Double> result = new ArrayList<>(dimension);
        for (int column = 0; column < dimension; column++) {
            double sum = 0;
            for (List<Double> vector : vectors) {
                if (vector.size() != dimension) {
                    throw new IllegalArgumentException("embedding vectors have inconsistent dimensions");
                }
                sum += vector.get(column);
            }
            result.add(sum / vectors.size());
        }
        return result;
    }

    private SearchResponse<RecallDocument> search(String algorithm, String query, String timeout) {
        try {
            return esService.search(alias(algorithm), query, RecallDocument.class, timeout);
        } catch (Exception e) {
            throw new IllegalStateException("Elasticsearch " + algorithm + " recall failed", e);
        }
    }

    private List<ScoreResult> scoredItems(SearchResponse<RecallDocument> response, boolean i2i) {
        if (response == null || response.hits() == null) {
            return Collections.emptyList();
        }
        List<ScoreResult> result = new ArrayList<>();
        response.hits().hits().forEach(hit -> {
            RecallDocument source = hit.source();
            if (source == null) {
                return;
            }
            String item = i2i ? source.getRightItem() : source.getItem();
            if (item != null) {
                double score = source.getScore() != null ? source.getScore() : (hit.score() != null ? hit.score() : 0d);
                result.add(new ScoreResult(item, score));
            }
        });
        return result;
    }

    private List<ScoreResult> scoredUsers(SearchResponse<RecallDocument> response) {
        if (response == null || response.hits() == null)
            return Collections.emptyList();
        return response.hits().hits().stream().filter(hit -> hit.source() != null && hit.source().getUser() != null)
            .map(hit -> new ScoreResult(hit.source().getUser(),
                hit.source().getScore() == null ? (hit.score() == null ? 0d : hit.score()) : hit.source().getScore()))
            .collect(Collectors.toList());
    }

    String alias(String algorithm) {
        return String.format("%s-%s-%s", indexPrefix, algorithm, aliasSuffix);
    }
}
