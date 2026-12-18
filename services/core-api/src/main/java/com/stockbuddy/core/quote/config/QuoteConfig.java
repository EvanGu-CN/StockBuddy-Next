package com.stockbuddy.core.quote.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Configuration
public class QuoteConfig {

    /**
     * Virtual threads make the bounded upstream wait cheap: the calling request thread
     * blocks only on a {@code Future}, never on a platform thread per in-flight call.
     */
    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService quoteUpstreamExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }
}
