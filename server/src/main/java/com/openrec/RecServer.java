package com.openrec;

import jakarta.json.spi.JsonProvider;
import org.eclipse.parsson.JsonProviderImpl;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class RecServer {

    public static void main(String[] args) {
        configureJsonProvider();
        SpringApplication.run(RecServer.class, args);
    }

    static void configureJsonProvider() {
        // ES 8.5 looks up JSON-P on each search. Avoid scanning nested JARs on the request path.
        System.getProperties().putIfAbsent(JsonProvider.JSONP_PROVIDER_FACTORY, JsonProviderImpl.class.getName());
    }
}
