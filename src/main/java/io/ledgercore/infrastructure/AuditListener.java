package io.ledgercore.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ledgercore.application.LedgerEvent;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
class AuditListener {
	private final JdbcClient jdbc;
	private final ObjectMapper json;
	private final MeterRegistry metrics;

	AuditListener(JdbcClient jdbc, ObjectMapper json, MeterRegistry metrics) {
		this.jdbc = jdbc;
		this.json = json;
		this.metrics = metrics;
	}

	@Transactional
	@KafkaListener(id = "ledger-audit", topics = "${ledger.outbox.topic:ledger.events.v1}",
			groupId = "${ledger.audit.group:ledger-audit-v1}", autoStartup = "${ledger.audit.enabled:true}")
	public void receive(String payload) throws JsonProcessingException {
		LedgerEvent event = json.readValue(payload, LedgerEvent.class);

		if (event.schemaVersion() != 1) {
			throw new IllegalArgumentException("Unsupported ledger event schema version.");
		}

		int inserted = jdbc.sql("""
				INSERT INTO processed_events(event_id, processed_at) VALUES (:id, clock_timestamp())
				ON CONFLICT (event_id) DO NOTHING
				""").param("id", event.eventId()).update();

		if (inserted == 0) {
			metrics.counter("ledger.audit.duplicates").increment();
			return;
		}

		jdbc.sql("""
				INSERT INTO audit_events(event_id, event_type, aggregate_id, occurred_at, schema_version)
				VALUES (:id, :type, :aggregate, :time, :version)
				""").param("id", event.eventId()).param("type", event.eventType().name())
				.param("aggregate", event.aggregateId()).param("time", PostgresLedgerStore.timestamp(event.occurredAt()))
				.param("version", event.schemaVersion()).update();
	}
}
