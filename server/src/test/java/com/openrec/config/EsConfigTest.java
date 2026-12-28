package com.openrec.config;

import java.io.IOException;
import java.util.Map;

import org.junit.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.InfoResponse;
import co.elastic.clients.transport.ElasticsearchTransport;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class EsConfigTest {
    private AnnotationConfigApplicationContext context(ElasticsearchTransport transport) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",
            Map.of("es.host", "localhost", "es.port", 9200, "es.user", "test", "es.password", "test")));
        EsConfig config = spy(new EsConfig());
        doReturn(transport).when(config).esTransport();
        context.registerBean(EsConfig.class, () -> config);
        return context;
    }

    @Test
    public void closesTransportWhenStartupProbeFails() throws Exception {
        ElasticsearchTransport transport = mock(ElasticsearchTransport.class);
        IOException failure = new IOException("ES unavailable");
        when(transport.performRequest(any(), any(), any())).thenThrow(failure);
        try (var context = context(transport)) {
            BeanCreationException error = assertThrows(BeanCreationException.class, context::refresh);
            assertSame(failure, error.getMostSpecificCause());
            verify(transport).close();
        }
    }

    @Test
    public void keepsTransportOpenUntilShutdown() throws Exception {
        ElasticsearchTransport transport = mock(ElasticsearchTransport.class);
        when(transport.performRequest(any(), any(), any())).thenReturn(mock(InfoResponse.class));
        try (var context = context(transport)) {
            context.refresh();
            assertSame(transport, context.getBean(ElasticsearchClient.class)._transport());
            verify(transport, never()).close();
        }
        verify(transport).close();
    }
}
