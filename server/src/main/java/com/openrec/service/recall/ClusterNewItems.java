package com.openrec.service.recall;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.openrec.proto.model.ScoreResult;
import com.openrec.service.es.EsService;
import com.openrec.util.JsonUtil;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch.core.SearchResponse;

/** Read-only merge of a published New release and the processor's latest changes. */
@Component
@Profile("cluster")
final class ClusterNewItems {
    private final EsService esService;
    private final String liveIndex;
    private volatile boolean liveObserved;

    ClusterNewItems(EsService esService, @Value("${recall.elasticsearch.index-prefix:openrec-recall}") String prefix) {
        this.esService = esService;
        this.liveIndex = prefix + "-new-live";
    }

    private SearchResponse<RecallDocument> changes(String query) throws IOException {
        try {
            var response = esService.search(liveIndex, query, RecallDocument.class, "1000ms");
            liveObserved = true;
            return response;
        } catch (ElasticsearchException error) {
            // A fresh Cluster may have a bootstrap alias but no item mutations yet.
            // Once observed, losing the delta index could expose deleted items.
            if (!liveObserved && error.status() == 404 && "index_not_found_exception".equals(error.error().type())) {
                return null;
            }
            throw error;
        }
    }

    // The live document wins even if it moved scenes, expired, was disabled or was deleted.
    // post_filter limits returned hits but keeps those overrides visible to the aggregation.
    private static String liveQuery(String scene, long start, long end, int size, List<String> baseIds) {
        String visible = """
            {"bool":{"filter":[{"term":{"scene":%s}},{"term":{"enabled":true}},
              {"range":{"publish_time":{"gte":%d,"lte":%d}}},
              {"bool":{"should":[{"term":{"expire_time":0}},{"range":{"expire_time":{"gt":%d}}}]}}]}}
            """.formatted(JsonUtil.objToJson(scene), start, end, end);
        String overrides = """
            {"terms":{"item":%s}}
            """.formatted(JsonUtil.objToJson(baseIds));
        // Avoid visiting every scene and tombstone. Subsequent pages only need the override IDs.
        String query = size == 0 ? overrides : """
            {"bool":{"should":[%s,%s]}}
            """.formatted(visible, overrides);
        String mask = baseIds.isEmpty() ? "" : """
            ,"aggregations":{"overrides":{"filter":%s,
            "aggregations":{"ids":{"terms":{"field":"item","size":%d}}}}}
            """.formatted(overrides, baseIds.size());
        return """
            {"query":%s,"post_filter":%s,"track_total_hits":false,
             "_source":{"includes":["item","publish_time"]},"sort":[{"publish_time":"desc"},{"item":"asc"}],"size":%d%s}
            """.formatted(query, visible, size, mask);
    }

    private static final Comparator<RecallDocument> NEWEST_FIRST =
        Comparator.comparing(RecallDocument::getPublishTime).reversed().thenComparing(RecallDocument::getItem);

    List<ScoreResult> newest(String alias, String scene, long start, long end, int size) throws IOException {
        String snapshot = alias;
        Map<String, RecallDocument> candidates = new LinkedHashMap<>();
        RecallDocument after = null;
        int pageSize = Math.min(10000, size + 32);
        int eligibleBase = 0;
        List<RecallDocument> recent = new ArrayList<>();
        int eligibleLive = 0;
        do {
            var base =
                esService.search(snapshot, ElasticsearchRecallStore.recentQuery(scene, start, end, pageSize, after),
                    RecallDocument.class, "1000ms");
            if (base.timedOut() || base.shards().failed().intValue() != 0) {
                throw new IllegalStateException("Incomplete new item index response");
            }
            List<RecallDocument> page = base.hits().hits().stream().map(hit -> hit.source()).toList();
            List<String> ids = page.stream().map(RecallDocument::getItem).toList();
            var live = changes(liveQuery(scene, start, end, after == null ? size : 0, ids));
            if (live == null) {
                return page.stream().limit(size).map(item -> new ScoreResult(item.getItem(), item.getScore())).toList();
            }
            if (live.timedOut() || live.shards().failed().intValue() != 0) {
                throw new IllegalStateException("Incomplete live item index response");
            }
            Set<String> changed = new HashSet<>();
            if (!ids.isEmpty()) {
                live.aggregations().get("overrides").filter().aggregations().get("ids").sterms().buckets().array()
                    .forEach(bucket -> changed.add(bucket.key().stringValue()));
            }
            for (var hit : live.hits().hits()) {
                RecallDocument item = hit.source();
                item.setScore(1d - (end - item.getPublishTime()) / (double)Math.max(1L, end - start));
                candidates.put(item.getItem(), item);
                recent.add(item);
            }
            for (RecallDocument item : page) {
                if (!changed.contains(item.getItem()) && candidates.putIfAbsent(item.getItem(), item) == null) {
                    eligibleBase++;
                }
            }
            if (page.size() < pageSize) {
                break;
            }
            // An alias switch during pagination must not mix two offline generations.
            snapshot = base.hits().hits().getFirst().index();
            after = page.getLast();
            // Count live hits only up to the page boundary. An older live hit must not
            // displace a newer unmasked hit on the next page.
            while (eligibleLive < recent.size() && NEWEST_FIRST.compare(recent.get(eligibleLive), after) <= 0) {
                eligibleLive++;
            }
        } while (eligibleBase + eligibleLive < size);
        return candidates.values().stream().sorted(NEWEST_FIRST).limit(size)
            .map(item -> new ScoreResult(item.getItem(), item.getScore())).toList();
    }
}
