package com.openrec;

import java.io.IOException;
import java.io.StringReader;
import java.net.URL;
import java.util.Enumeration;

import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.json.JsonpUtils;
import jakarta.json.spi.JsonProvider;
import org.eclipse.parsson.JsonProviderImpl;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.*;

public class RecServerTest {
    private static final String KEY = JsonProvider.JSONP_PROVIDER_FACTORY;
    private final String original = System.getProperty(KEY);

    @After
    public void restoreProvider() {
        if (original == null) {
            System.clearProperty(KEY);
        } else {
            System.setProperty(KEY, original);
        }
    }

    @Test
    public void preservesExplicitProvider() {
        System.setProperty(KEY, "custom.Provider");
        RecServer.configureJsonProvider();
        assertEquals("custom.Provider", System.getProperty(KEY));
    }

    @Test
    public void elasticsearchParsesQueriesWithoutLookingUpServiceDescriptors() {
        System.clearProperty(KEY);
        RecServer.configureJsonProvider();
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try {
            Thread.currentThread().setContextClassLoader(new ClassLoader(previous) {
                @Override
                public Enumeration<URL> getResources(String name) throws IOException {
                    assertNotEquals("META-INF/services/jakarta.json.spi.JsonProvider", name);
                    return super.getResources(name);
                }
            });
            assertEquals(JsonProviderImpl.class, JsonpUtils.provider().getClass());
            SearchRequest request = SearchRequest.of(b -> b.withJson(new StringReader("{\"size\":10}")));
            assertEquals(Integer.valueOf(10), request.size());
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }
}
