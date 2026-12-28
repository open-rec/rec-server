package com.openrec.service.es;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.bulk.OperationType;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.indices.DeleteIndexRequest;
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesClient;
import co.elastic.clients.elasticsearch.indices.ExistsRequest;
import co.elastic.clients.transport.endpoints.BooleanResponse;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class EsServiceUnitTest {

    @Test
    public void reportsPartialBulkFailureWithoutResendingAcceptedItems() throws IOException {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        var response = BulkResponse.of(b -> b.errors(true).took(1)
            .items(i -> i.index("idx").id("1").operationType(OperationType.Index).status(201))
            .items(i -> i.index("idx").id("2").operationType(OperationType.Index).status(400)
                .error(e -> e.type("document_parsing_exception").reason("invalid vector"))));
        when(client.bulk(any(BulkRequest.class))).thenReturn(response);
        EsService service = new EsService();
        ReflectionTestUtils.setField(service, "esClient", client);
        IOException failure = org.junit.Assert.assertThrows(IOException.class,
            () -> service.bulk("idx", Arrays.asList(Pair.of(1, "ok"), Pair.of(2, "bad"))));
        assertTrue(failure.getMessage().contains("1/2"));
        assertTrue(failure.getMessage().contains("document_parsing_exception"));
        verify(client, times(1)).bulk(any(BulkRequest.class));
    }

    @Test
    public void existingIndexDeleteBulkAndSearchDelegateToClient() throws IOException {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        ElasticsearchIndicesClient indices = mock(ElasticsearchIndicesClient.class);
        when(client.indices()).thenReturn(indices);
        when(indices.exists(any(ExistsRequest.class))).thenReturn(new BooleanResponse(true));
        EsService service = new EsService();
        ReflectionTestUtils.setField(service, "esClient", client);
        assertTrue(service.createIndex("idx", "{}"));
        service.deleteIndex("idx");
        verify(indices).delete(any(DeleteIndexRequest.class));
        when(client.bulk(any(BulkRequest.class))).thenReturn(mock(BulkResponse.class));
        service.bulk("idx", Arrays.asList(Pair.of(1, "one"), Pair.of(2, "two")));
        verify(client).bulk(argThat((BulkRequest request) -> request.operations().size() == 2));

        SearchResponse<String> response = mock(SearchResponse.class);
        when(client.search(any(SearchRequest.class), eq(String.class))).thenReturn(response);
        assertSame(response, service.search("idx", "{\"query\":{\"match_all\":{}}}", String.class));
        assertSame(response, service.search("idx", "{\"query\":{\"match_all\":{}}}", String.class, "20ms"));
        verify(client, times(2)).search(any(SearchRequest.class), eq(String.class));
    }
}
