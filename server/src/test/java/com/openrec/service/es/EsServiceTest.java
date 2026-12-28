package com.openrec.service.es;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import org.apache.commons.lang3.tuple.Pair;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.IfProfileValue;
import org.springframework.test.context.junit4.SpringRunner;

import com.openrec.RecServer;
import com.openrec.proto.model.VectorResult;

import co.elastic.clients.elasticsearch.ElasticsearchClient;

@RunWith(SpringRunner.class)
@SpringBootTest(classes = RecServer.class)
@IfProfileValue(name = "openrec.live.stores", value = "true")
public class EsServiceTest {
    @Autowired
    private EsService esService;
    @Autowired
    private ElasticsearchClient client;

    @Test
    public void checksPartialWritesAndSearchesAcceptedVectors() throws IOException {
        String index = "openrec-vector-it-" + UUID.randomUUID();
        String mapping = """
            {"mappings":{"properties":{
                "vector":{"type":"dense_vector","dims":3,"index":true,"similarity":"l2_norm"},
                "id":{"type":"keyword"}
            }}}
            """;
        assertTrue(esService.createIndex(index, mapping));
        try {
            var valid = new VectorResult("3", List.of(0.1, 0.2, 0.3));
            var invalid = new VectorResult("4", List.of(0.1, 0.2));
            IOException failure = assertThrows(IOException.class,
                () -> esService.bulk(index, List.of(Pair.of(3, valid), Pair.of(4, invalid))));
            assertTrue(failure.getMessage().contains("1/2"));
            client.indices().refresh(r -> r.index(index));
            var hits = esService.search(index, "{\"query\":{\"match_all\":{}}}", VectorResult.class).hits().hits();
            assertEquals(1, hits.size());
            assertEquals("3", hits.getFirst().id());
        } finally {
            esService.deleteIndex(index);
        }
    }
}
