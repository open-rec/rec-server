package com.openrec.service.recall;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.StringReader;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.openrec.proto.model.ScoreResult;
import com.openrec.service.es.EsService;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.ErrorResponse;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.json.JsonData;
import jakarta.json.Json;

public class RecallStoreUnitTest {

    @Test
    public void elasticsearchIsAvailableWithoutStoreSelection() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("esService", mock(EsService.class));
            context.scan("com.openrec.service.recall");
            context.refresh();
            assertEquals(1, context.getBeansOfType(RecallStore.class).size());
            assertSame(context.getBean(ElasticsearchRecallStore.class), context.getBean(RecallStore.class));
        }
    }

    @Test
    public void newSnapshotQueriesParseWithTheServingClient() {
        var cursor = document("home", "last", null, 0.5);
        cursor.setPublishTime(150L);
        for (var after : Arrays.asList(null, cursor)) {
            var query = ElasticsearchRecallStore.recentQuery("home", 100, 200, 10, after);
            var request = SearchRequest.of(r -> r.index("new").withJson(new StringReader(query)));
            assertEquals(List.of("item", "score", "publish_time"), request.source().filter().includes());
            assertEquals(after == null ? 0 : 2, request.searchAfter().size());
        }
    }

    @Test
    public void standaloneReadsOnlyTheOfflineAlias() throws IOException {
        EsService es = mock(EsService.class);
        var store = elasticsearchStore(es);
        var item = document("home", "offline", null, 0.9);
        item.setPublishTime(150L);
        when(es.search(eq("openrec-recall-new-active"), anyString(), eq(RecallDocument.class), eq("1000ms")))
            .thenReturn(response(item, 1.0));
        assertEquals(List.of("offline"), ids(store.newest("new", "home", 100, 200, 10)));
        verify(es).search(eq("openrec-recall-new-active"), anyString(), eq(RecallDocument.class), eq("1000ms"));
        org.mockito.Mockito.verifyNoMoreInteractions(es);
    }

    @Test
    public void missingLiveIndexOnlyAllowsBootstrapBeforeFirstObservation() throws IOException {
        EsService es = mock(EsService.class);
        var reader = new ClusterNewItems(es, "example");
        var missing = new ElasticsearchException("search",
            ErrorResponse.of(r -> r.status(404).error(e -> e.type("index_not_found_exception").reason("missing"))));
        var item = document("home", "bootstrap", null, 0.9);
        item.setPublishTime(150L);
        when(es.search(eq("snapshot"), anyString(), eq(RecallDocument.class), anyString()))
            .thenReturn(response(item, 1.0)).thenReturn(response(List.of())).thenReturn(response(item, 1.0));
        when(es.search(eq("example-new-live"), anyString(), eq(RecallDocument.class), anyString())).thenThrow(missing)
            .thenReturn(response(List.of())).thenThrow(missing);
        assertEquals(List.of("bootstrap"), ids(reader.newest("snapshot", "home", 100, 200, 10)));
        assertEquals(List.of(), reader.newest("snapshot", "home", 100, 200, 10));
        assertThrows(ElasticsearchException.class, () -> reader.newest("snapshot", "home", 100, 200, 10));
    }

    @Test
    public void elasticsearchUsesAlgorithmAliasesAndSceneFilters() throws IOException {
        EsService es = mock(EsService.class);
        ElasticsearchRecallStore store = elasticsearchStore(es);

        SearchResponse<RecallDocument> hotResponse = response(document("scene-1", "hot-1", null, 0.9), 1.0);
        when(es.search(eq("openrec-recall-hot-active"), anyString(), eq(RecallDocument.class), eq("1000ms")))
            .thenReturn(hotResponse);
        assertEquals(Collections.singletonList("hot-1"), ids(store.hot("hot", "scene-1", 10)));
        verify(es).search(eq("openrec-recall-hot-active"), org.mockito.ArgumentMatchers.contains("scene-1"),
            eq(RecallDocument.class), eq("1000ms"));

        RecallDocument original = document("scene-1", "new-1", null, 0.75);
        original.setPublishTime(150L);
        SearchResponse<RecallDocument> newResponse = response(original, 1.0);
        RecallDocument article = document("scene-1", "live", null, 0);
        article.setPublishTime(190L);
        ReflectionTestUtils.setField(store, "clusterNewItems", new ClusterNewItems(es, "openrec-recall"));
        SearchResponse<RecallDocument> live = SearchResponse.of(r -> r.took(1).timedOut(false)
            .shards(sh -> sh.total(1).successful(1).failed(0))
            .hits(h -> h.hits(hit -> hit.index("idx").id("live").source(article)))
            .aggregations("overrides", agg -> agg.filter(f -> f.docCount(1).aggregations("ids",
                ids -> ids.sterms(t -> t
                    .buckets(b -> b.array(List.of(co.elastic.clients.elasticsearch._types.aggregations.StringTermsBucket
                        .of(bucket -> bucket.key("new-1").docCount(1))))))))));
        when(es.search(eq("openrec-recall-new-live"), anyString(), eq(RecallDocument.class), eq("1000ms")))
            .thenReturn(live);
        when(es.search(eq("openrec-recall-new-active"), anyString(), eq(RecallDocument.class), eq("1000ms")))
            .thenReturn(newResponse);
        List<ScoreResult> result = store.newest("new", "scene-1", 100, 200, 10);
        assertEquals(List.of("live"), ids(result));
        assertEquals(0.9, result.getFirst().getScore(), 0.000001);
        verify(es).search(eq("openrec-recall-new-active"), org.mockito.ArgumentMatchers.contains("publish_time"),
            eq(RecallDocument.class), eq("1000ms"));
    }

    @Test
    public void olderLiveItemDoesNotHideNextPageWhenFirstPageIsMasked() throws IOException {
        EsService es = mock(EsService.class);
        var store = elasticsearchStore(es);
        var page = java.util.stream.IntStream.range(0, 33).mapToObj(i -> {
            var item = document("scene", "old-" + i, "old-" + i, 0.9);
            item.setPublishTime(190L - i);
            return item;
        }).toList();
        var buckets = page.stream().map(item -> co.elastic.clients.elasticsearch._types.aggregations.StringTermsBucket
            .of(bucket -> bucket.key(item.getItem()).docCount(1))).toList();
        var fallback = document("scene", "fallback", null, 0.8);
        fallback.setPublishTime(150L);
        var older = document("scene", "older", null, 0.1);
        older.setPublishTime(110L);
        ReflectionTestUtils.setField(store, "clusterNewItems", new ClusterNewItems(es, "openrec-recall"));
        when(es.search(eq("openrec-recall-new-active"), anyString(), eq(RecallDocument.class), anyString()))
            .thenReturn(response(page));
        when(es.search(eq("idx"), anyString(), eq(RecallDocument.class), anyString()))
            .thenReturn(response(fallback, 1.0));
        SearchResponse<RecallDocument> live = SearchResponse.of(r -> r.took(1).timedOut(false)
            .shards(sh -> sh.total(1).successful(1).failed(0))
            .hits(h -> h.hits(hit -> hit.index("idx").id("older").source(older)))
            .aggregations("overrides", agg -> agg.filter(
                f -> f.docCount(33).aggregations("ids", ids -> ids.sterms(t -> t.buckets(b -> b.array(buckets)))))));
        SearchResponse<RecallDocument> empty = SearchResponse.of(r -> r.took(1).timedOut(false)
            .shards(sh -> sh.total(1).successful(1).failed(0)).hits(h -> h.hits(List.of()))
            .aggregations("overrides", agg -> agg.filter(
                f -> f.docCount(0).aggregations("ids", ids -> ids.sterms(t -> t.buckets(b -> b.array(List.of())))))));
        when(es.search(eq("openrec-recall-new-live"), anyString(), eq(RecallDocument.class), anyString()))
            .thenReturn(live).thenReturn(empty);
        assertEquals(List.of("fallback"), ids(store.newest("new", "scene", 100, 200, 1)));
        verify(es).search(eq("idx"), org.mockito.ArgumentMatchers.contains("search_after"), eq(RecallDocument.class),
            anyString());
    }

    @Test
    public void elasticsearchI2iSumsDuplicateCandidateScores() throws IOException {
        EsService es = mock(EsService.class);
        ElasticsearchRecallStore store = elasticsearchStore(es);
        SearchResponse<RecallDocument> i2iResponse = response(Arrays.asList(document("scene-1", null, "same", 0.7),
            document("scene-1", null, "other", 0.8), document("scene-1", null, "same", 0.6)));
        when(es.search(eq("openrec-recall-item-cf-i2i-active"), anyString(), eq(RecallDocument.class), eq("1000ms")))
            .thenReturn(i2iResponse);

        List<ScoreResult> result = store.i2i("item-cf-i2i", "scene-1", Arrays.asList("a", "b"), 2);
        assertEquals(Arrays.asList("same", "other"), ids(result));
        assertEquals(1.3, result.get(0).getScore(), 0.000001);
        assertEquals(0.8, result.get(1).getScore(), 0.000001);
    }

    @Test
    public void elasticsearchU2iUsesConfiguredAliasAndUserKey() throws IOException {
        EsService es = mock(EsService.class);
        ElasticsearchRecallStore store = elasticsearchStore(es);
        SearchResponse<RecallDocument> response = response(document("scene-1", "personal", null, 0.8), 1.0);
        when(es.search(eq("openrec-recall-user-cf-u2i-active"), anyString(), eq(RecallDocument.class), eq("1000ms")))
            .thenReturn(response);

        assertEquals(Collections.singletonList("personal"), ids(store.u2i("user-cf-u2i", "scene-1", "user-1", 10)));
        verify(es).search(eq("openrec-recall-user-cf-u2i-active"), org.mockito.ArgumentMatchers.contains("user-1"),
            eq(RecallDocument.class), eq("1000ms"));
    }

    @Test
    public void elasticsearchEmbeddingReadsIdFieldFromExistingIndex() throws IOException {
        EsService es = mock(EsService.class);
        ElasticsearchRecallStore store = elasticsearchStore(es);

        RecallDocument trigger = new RecallDocument();
        trigger.setId("trigger");
        trigger.setVector(Arrays.asList(1.0, 2.0));
        when(es.search(eq("scene-1-item-seq-emb-index"), anyString(), eq(RecallDocument.class), eq("50ms")))
            .thenReturn(response(trigger, 1.0), vectorHits("embedding-result", 0.75));

        List<ScoreResult> result =
            store.embedding("item-seq-emb", "scene-1", Collections.singletonList("trigger"), 5, 50);
        assertEquals(Collections.singletonList("embedding-result"), ids(result));
        assertEquals(0.75, result.get(0).getScore(), 0.000001);
    }

    @Test
    public void elasticsearchQueryEmbeddingSearchesDirectlyWithRequestedSize() throws IOException {
        EsService es = mock(EsService.class);
        ElasticsearchRecallStore store = elasticsearchStore(es);
        when(es.search(eq("query-title-emb-index"), anyString(), eq(RecallDocument.class), eq("50ms")))
            .thenReturn(vectorHits("query-result", 0.85));

        List<ScoreResult> result = store.queryEmbedding("query-title-emb", Arrays.asList(1.0, 2.0), 25, 50);
        assertEquals(Collections.singletonList("query-result"), ids(result));
        assertEquals(0.85, result.get(0).getScore(), 0.000001);
        verify(es).search(eq("query-title-emb-index"),
            org.mockito.ArgumentMatchers.argThat(query -> query.contains("\"k\":25,\"num_candidates\":50")
                && query.contains("\"_source\":false") && query.contains("\"docvalue_fields\":[\"id\"]")),
            eq(RecallDocument.class), eq("50ms"));

        assertEquals(Collections.emptyList(),
            store.queryEmbedding("query-title-emb", Arrays.asList(1.0, Double.NaN), 25, 50));
    }

    @Test
    public void elasticsearchTextSearchUsesBm25ScoreAndSceneFilter() throws IOException {
        EsService es = mock(EsService.class);
        ElasticsearchRecallStore store = elasticsearchStore(es);
        RecallDocument recalled = new RecallDocument();
        recalled.setScene("scene-1");
        recalled.setItem("track-1");
        when(es.search(eq("openrec-recall-item-search-active"), anyString(), eq(RecallDocument.class), eq("50ms")))
            .thenReturn(response(recalled, 3.25));

        List<ScoreResult> result =
            store.textSearch("item-search", "scene-1", "blue train", "text", "30%", "item", 25, 50);

        assertEquals(Collections.singletonList("track-1"), ids(result));
        assertEquals(3.25, result.get(0).getScore(), 0.000001);
        verify(es).search(eq("openrec-recall-item-search-active"),
            org.mockito.ArgumentMatchers.contains("minimum_should_match"), eq(RecallDocument.class), eq("50ms"));
    }

    @Test
    public void elasticsearchUserSearchReturnsUserIdsAndBm25Score() throws IOException {
        EsService es = mock(EsService.class);
        ElasticsearchRecallStore store = elasticsearchStore(es);
        RecallDocument recalled = new RecallDocument();
        recalled.setUser("user-2");
        recalled.setItem("wrong-item");
        when(es.search(eq("openrec-recall-user-search-active"), anyString(), eq(RecallDocument.class), eq("50ms")))
            .thenReturn(response(recalled, 2.5));
        List<ScoreResult> result = store.textSearch("user-search", "scene-1", "jazz", "text", "30%", "user", 25, 50);
        assertEquals(Collections.singletonList("user-2"), ids(result));
        assertEquals(2.5, result.get(0).getScore(), 0.000001);
    }

    @Test
    public void vectorAverageRejectsMixedDimensions() {
        assertEquals(Arrays.asList(2.0, 3.0),
            ElasticsearchRecallStore.average(Arrays.asList(Arrays.asList(1.0, 2.0), Arrays.asList(3.0, 4.0))));
        try {
            ElasticsearchRecallStore.average(Arrays.asList(Arrays.asList(1.0), Arrays.asList(2.0, 3.0)));
            throw new AssertionError("expected inconsistent vector dimensions to fail");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static ElasticsearchRecallStore elasticsearchStore(EsService es) {
        ElasticsearchRecallStore store = new ElasticsearchRecallStore();
        ReflectionTestUtils.setField(store, "esService", es);
        ReflectionTestUtils.setField(store, "indexPrefix", "openrec-recall");
        ReflectionTestUtils.setField(store, "aliasSuffix", "active");
        ReflectionTestUtils.setField(store, "maxI2iHits", 10000);
        return store;
    }

    private static RecallDocument document(String scene, String item, String rightItem, double score) {
        RecallDocument document = new RecallDocument();
        document.setScene(scene);
        document.setItem(item);
        document.setRightItem(rightItem);
        document.setScore(score);
        return document;
    }

    private static SearchResponse<RecallDocument> vectorHits(String id, double score) {
        // Elasticsearch document ids are internal. Only the keyword field identifies a candidate.
        Hit<RecallDocument> missing = Hit.of(h -> h.index("idx").id("missing"));
        Hit<RecallDocument> hit = Hit.of(h -> h.index("idx").id("internal").score(score).fields("id",
            JsonData.of(Json.createArrayBuilder().add(id).build())));
        return responseFromHits(Arrays.asList(missing, hit));
    }

    private static SearchResponse<RecallDocument> response(RecallDocument document, double score) {
        String id = document.getItem() != null ? document.getItem() : document.getId();
        Hit<RecallDocument> hit = Hit.of(builder -> builder.index("idx").id(id).source(document).score(score));
        return responseFromHits(Collections.singletonList(hit));
    }

    private static SearchResponse<RecallDocument> response(List<RecallDocument> documents) {
        List<Hit<RecallDocument>> hits = documents.stream()
            .map(document -> Hit.<
                RecallDocument>of(builder -> builder.index("idx").id(document.getRightItem()).source(document)))
            .collect(Collectors.toList());
        return responseFromHits(hits);
    }

    private static SearchResponse<RecallDocument> responseFromHits(List<Hit<RecallDocument>> hitList) {
        return SearchResponse.of(builder -> builder.took(1).timedOut(false)
            .shards(shards -> shards.total(1).successful(1).failed(0)).hits(hits -> hits.hits(hitList)));
    }

    private static List<String> ids(List<ScoreResult> results) {
        return results.stream().map(ScoreResult::getId).collect(Collectors.toList());
    }
}
