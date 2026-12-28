package com.openrec.config;

import java.io.IOException;

import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.elasticsearch.client.RestClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import lombok.extern.slf4j.Slf4j;
import nl.altindag.ssl.SSLFactory;

@Slf4j
@Configuration
public class EsConfig {

    @Value("${es.host}")
    private String host;

    @Value("${es.port}")
    private int port;

    @Value("${es.user}")
    private String user;

    @Value("${es.password}")
    private String password;

    // A single request fans out to several concurrent searches against the same ES endpoint.
    @Value("${es.max-connections:24}")
    private int maxConnections = 24;

    // Register the transport before probing ES so a failed context refresh also stops its I/O threads.
    @Bean(destroyMethod = "close")
    @Lazy
    public ElasticsearchTransport esTransport() {
        SSLFactory sslFactory = SSLFactory.builder().withUnsafeTrustMaterial().withUnsafeHostnameVerifier().build();
        CredentialsProvider credentialsProvider = new BasicCredentialsProvider();
        credentialsProvider.setCredentials(AuthScope.ANY, new UsernamePasswordCredentials(user, password));
        JacksonJsonpMapper mapper = new JacksonJsonpMapper();
        RestClient restClient =
            RestClient.builder(new HttpHost(host, port, "https"))
                .setHttpClientConfigCallback(httpAsyncClientBuilder -> httpAsyncClientBuilder
                    .setMaxConnPerRoute(maxConnections).setMaxConnTotal(maxConnections)
                    .setDefaultCredentialsProvider(credentialsProvider).setSSLContext(sslFactory.getSslContext())
                    .setSSLHostnameVerifier(sslFactory.getHostnameVerifier()))
                .build();
        return new RestClientTransport(restClient, mapper);
    }

    @Bean
    public ElasticsearchClient esClient(ElasticsearchTransport transport) throws IOException {
        ElasticsearchClient esClient = new ElasticsearchClient(transport);
        log.info("elasticsearch cluster info:{}", esClient.info());
        return esClient;
    }
}
