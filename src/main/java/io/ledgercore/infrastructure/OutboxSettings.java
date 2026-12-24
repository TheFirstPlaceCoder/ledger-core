package io.ledgercore.infrastructure;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Bounded publisher settings
 *
 * @param topic Kafka destination topic
 * @param batchSize maximum rows held by one claim
 * @param maxAttempts maximum broker failures before quarantine
 * @param backoffMs first retry delay in milliseconds
 */
@Validated
@ConfigurationProperties("ledger.outbox")
public record OutboxSettings(
		@DefaultValue("ledger.events.v1") @Pattern(regexp = "[A-Za-z0-9_-][A-Za-z0-9_.-]{0,248}") String topic,
		@DefaultValue("8") @Min(1) @Max(8) int batchSize,
		@DefaultValue("12") @Min(1) @Max(30) int maxAttempts,
		@DefaultValue("1000") @Min(50) @Max(60000) long backoffMs) { }
