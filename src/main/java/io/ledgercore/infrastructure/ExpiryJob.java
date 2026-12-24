package io.ledgercore.infrastructure;

import java.util.UUID;

import io.ledgercore.application.LedgerService;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "ledger.expiry.enabled", havingValue = "true", matchIfMissing = true)
final class ExpiryJob {
	private static final Logger LOG = LoggerFactory.getLogger(ExpiryJob.class);
	private static final int BATCH_SIZE = 50;

	private final LedgerService ledger;
	private final MeterRegistry metrics;

	ExpiryJob(LedgerService ledger, MeterRegistry metrics) {
		this.ledger = ledger;
		this.metrics = metrics;
	}

	@Scheduled(fixedDelayString = "${ledger.expiry.interval:1000}")
	void expireDue() {
		for (UUID candidate : ledger.expiryCandidates(BATCH_SIZE)) {
			try {
				if (ledger.expire(candidate)) {
					metrics.counter("ledger.holds.expired").increment();
				}
			} catch (TransientDataAccessException exception) {
				LOG.warn("Hold expiry deferred holdId={} cause={}", candidate, exception.getClass().getSimpleName());
			}
		}
	}
}
