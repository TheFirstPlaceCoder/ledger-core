package io.ledgercore.api;

import java.time.Clock;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import io.ledgercore.infrastructure.OutboxSettings;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Standalone LedgerCore application entry point */
@SpringBootApplication(scanBasePackages = "io.ledgercore")
@EnableScheduling
@EnableConfigurationProperties({AccessSettings.class, OutboxSettings.class})
public class LedgerCoreApplication {
	/**
	 * Starts the HTTP API and configured background workers
	 *
	 * @param args Spring Boot command line arguments
	 */
	public static void main(String[] args) {
		SpringApplication.run(LedgerCoreApplication.class, args);
	}

	@Bean
	Clock ledgerClock() {
		return Clock.systemUTC();
	}

	@Bean
	Jackson2ObjectMapperBuilderCustomizer strictJson() {
		return builder -> builder.postConfigurer(mapper -> {
			mapper.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
					DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
			mapper.coercionConfigFor(LogicalType.Integer)
					.setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
					.setCoercion(CoercionInputShape.String, CoercionAction.Fail)
					.setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail);
		});
	}
}
