package io.ledgercore.infrastructure;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.common.KafkaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
final class OutboxPublisher {
	private static final Logger LOG = LoggerFactory.getLogger(OutboxPublisher.class);
	private static final long LEASE_MILLIS = 60_000;
	private static final long ACK_TIMEOUT_MILLIS = 4_000;
	private static final long MAX_BACKOFF_MILLIS = 300_000;
	private static final int MAX_BACKOFF_SHIFT = 16;

	private final OutboxRepository repository;
	private final KafkaTemplate<String, String> kafka;
	private final OutboxSettings settings;
	private final MeterRegistry metrics;

	OutboxPublisher(OutboxRepository repository, KafkaTemplate<String, String> kafka, OutboxSettings settings,
			MeterRegistry metrics) {
		this.repository = repository;
		this.kafka = kafka;
		this.settings = settings;
		this.metrics = metrics;
	}

	void publishBatch() {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("Publisher must run outside a database transaction.");
		}

		if (Thread.currentThread().isInterrupted()) {
			return;
		}

		for (OutboxRepository.Claim claim : repository.claim(settings.batchSize(), LEASE_MILLIS)) {
			if (Thread.currentThread().isInterrupted() || !send(claim)) {
				return;
			}
		}
	}

	private boolean send(OutboxRepository.Claim claim) {
		try {
			kafka.send(settings.topic(), claim.aggregateId().toString(), claim.payload())
					.get(ACK_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return false;
		} catch (ExecutionException exception) {
			retry(claim, exception.getCause().getClass().getSimpleName());
			return true;
		} catch (TimeoutException | KafkaException | org.springframework.kafka.KafkaException exception) {
			if (Thread.currentThread().isInterrupted()) {
				return false;
			}

			retry(claim, exception.getClass().getSimpleName());
			return true;
		}

		if (repository.published(claim)) {
			metrics.counter("ledger.outbox.published").increment();
		}

		return true;
	}

	private void retry(OutboxRepository.Claim claim, String reason) {
		boolean terminal = claim.attempts() >= settings.maxAttempts();
		long delay = Math.min(MAX_BACKOFF_MILLIS, settings.backoffMs()
				* (1L << Math.min(MAX_BACKOFF_SHIFT, claim.attempts() - 1)));

		if (repository.failed(claim, reason, delay, terminal)) {
			metrics.counter("ledger.outbox.failures", "terminal", Boolean.toString(terminal)).increment();

			if (terminal) {
				LOG.error("Outbox event quarantined eventId={} attempts={} cause={}",
						claim.eventId(), claim.attempts(), reason);
			} else {
				LOG.warn("Outbox publish deferred eventId={} attempt={} cause={}",
						claim.eventId(), claim.attempts(), reason);
			}
		}
	}
}
