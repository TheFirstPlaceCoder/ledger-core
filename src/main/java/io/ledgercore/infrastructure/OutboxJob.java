package io.ledgercore.infrastructure;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "ledger.outbox.enabled", havingValue = "true", matchIfMissing = true)
final class OutboxJob {
	private final OutboxPublisher publisher;
	private final KafkaAdmin kafkaAdmin;
	private boolean initialized;

	OutboxJob(OutboxPublisher publisher, KafkaAdmin kafkaAdmin) {
		this.publisher = publisher;
		this.kafkaAdmin = kafkaAdmin;
	}

	@Scheduled(fixedDelayString = "${ledger.outbox.interval:250}")
	void publishDue() {
		if (!initialized) {
			initialized = kafkaAdmin.initialize();
		}

		if (!initialized) {
			return;
		}

		publisher.publishBatch();
	}
}
