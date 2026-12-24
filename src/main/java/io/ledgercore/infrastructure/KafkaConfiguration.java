package io.ledgercore.infrastructure;

import java.util.Map;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.kafka.DefaultKafkaProducerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration(proxyBeanMethods = false)
class KafkaConfiguration {
	@Bean
	NewTopic ledgerTopic(OutboxSettings settings) {
		return TopicBuilder.name(settings.topic()).partitions(3).replicas(1).build();
	}

	@Bean
	DefaultErrorHandler auditErrorHandler() {
		DefaultErrorHandler handler = new DefaultErrorHandler(new FixedBackOff(1000, FixedBackOff.UNLIMITED_ATTEMPTS));
		handler.setClassifications(Map.of(Exception.class, true), true);

		return handler;
	}

	@Bean
	DefaultKafkaProducerFactoryCustomizer producerShutdown() {
		return factory -> factory.setPhysicalCloseTimeout(5);
	}
}
