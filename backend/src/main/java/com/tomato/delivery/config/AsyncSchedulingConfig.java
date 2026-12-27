package com.tomato.delivery.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

@Configuration(proxyBeanMethods = false)
@EnableAsync
@EnableScheduling
public class AsyncSchedulingConfig {

    private static final Logger log = LoggerFactory.getLogger(AsyncSchedulingConfig.class);

    @Bean(name = "dispatchExecutor")
    public Executor dispatchExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(500);
        executor.setThreadNamePrefix("dispatch-worker-");
        // Never block HTTP threads under saturation: persisted dispatch_jobs will be drained by the scheduled poller
        executor.setRejectedExecutionHandler((r, pool) ->
                log.warn("Dispatch executor saturated; job remains queued in PostgreSQL for scheduled worker pickup"));
        executor.initialize();
        return executor;
    }
}
