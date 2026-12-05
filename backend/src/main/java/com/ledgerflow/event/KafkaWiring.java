package com.ledgerflow.event;

import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.stereotype.Component;

@Configuration
@ConditionalOnProperty(name = "ledgerflow.events.enabled", havingValue = "true")
class KafkaWiring {

    @Bean
    NewTopic events(@Value("${ledgerflow.events.topic}") String topic) {
        return new NewTopic(topic, 3, (short) 1);
    }

    @Bean
    NewTopic deadLetters(@Value("${ledgerflow.events.topic}") String topic) {
        return new NewTopic(topic + ".DLT", 1, (short) 1);
    }

    /** Bounded retries with backoff, then the message is parked in the dead-letter table and topic. */
    @Bean
    DefaultErrorHandler kafkaFailureHandler(JdbcClient jdbc, KafkaTemplate<String, String> kafka, MeterRegistry metrics,
            @Value("${ledgerflow.events.topic}") String topic) {
        var backoff = new ExponentialBackOffWithMaxRetries(4);
        backoff.setInitialInterval(200);
        backoff.setMultiplier(2);
        var handler = new DefaultErrorHandler((record, ex) -> {
            String value = String.valueOf(record.value());
            Throwable root = ex.getCause() == null ? ex : ex.getCause();
            jdbc.sql("INSERT INTO dead_letter (source, error, payload) VALUES ('CONSUMER', ?, ?)")
                    .params(root.getClass().getSimpleName(), value).update();
            kafka.send(topic + ".DLT", value);
            metrics.counter("ledgerflow.dead.letters").increment();
        }, backoff);
        handler.addNotRetryableExceptions(IllegalArgumentException.class);
        return handler;
    }

    @Component
    @ConditionalOnProperty(name = "ledgerflow.events.enabled", havingValue = "true")
    static class Listener {
        private final EventConsumer consumer;

        Listener(EventConsumer consumer) {
            this.consumer = consumer;
        }

        @KafkaListener(topics = "${ledgerflow.events.topic}")
        void on(String message) {
            consumer.handle(message);
        }
    }
}
