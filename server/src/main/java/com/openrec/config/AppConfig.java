package com.openrec.config;

import org.springframework.boot.jackson.autoconfigure.JsonFactoryBuilderCustomizer;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

import tools.jackson.core.util.JsonRecyclerPools;

@Configuration
public class AppConfig {

    @Bean
    public JsonFactoryBuilderCustomizer jsonBufferRecycling() {
        // One Combine task decodes an entire Redis MGET on the same thread.
        // Reuse parser buffers there without contending on a shared deque per candidate.
        return builder -> builder.recyclerPool(JsonRecyclerPools.threadLocalPool());
    }

    @Bean
    public static PropertySourcesPlaceholderConfigurer getPropertyPlaceholderConfigurer() {
        PropertySourcesPlaceholderConfigurer ppc = new PropertySourcesPlaceholderConfigurer();
        ppc.setLocation(new ClassPathResource("application.properties"));
        ppc.setIgnoreUnresolvablePlaceholders(true);
        return ppc;
    }
}
