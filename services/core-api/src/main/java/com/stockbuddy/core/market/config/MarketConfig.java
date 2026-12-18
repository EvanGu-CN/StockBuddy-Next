package com.stockbuddy.core.market.config;

import com.stockbuddy.core.market.engine.IndexPercentileEngine;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Configuration
public class MarketConfig {

    /**
     * Market snapshots fan out to several upstream calls; virtual threads keep the bounded
     * wait cheap because the caller only blocks on a {@code Future}.
     */
    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService marketUpstreamExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    @Bean
    public IndexPercentileEngine indexPercentileEngine(MarketProperties properties) {
        return new IndexPercentileEngine(properties.getMinSamples());
    }
}
