package io.ledgercore.infrastructure;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class OutboxRepository {
	private final JdbcClient jdbc;

	OutboxRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	List<Claim> claim(int limit, long leaseMillis) {
		UUID token = UUID.randomUUID();

		return jdbc.sql("""
				WITH candidates AS (
				  SELECT event_id FROM outbox_events
				  WHERE published_at IS NULL AND failed_at IS NULL AND next_attempt_at <= statement_timestamp()
				  ORDER BY next_attempt_at, event_id LIMIT :limit FOR UPDATE SKIP LOCKED
				), deadline AS (
				  SELECT statement_timestamp() + :leaseMillis * interval '1 millisecond' AS expires
				)
				UPDATE outbox_events o
				SET lease_token = :token, lease_until = deadline.expires, next_attempt_at = deadline.expires,
					attempts = attempts + 1
				FROM candidates, deadline WHERE o.event_id = candidates.event_id
				RETURNING o.event_id, o.aggregate_id, o.payload::text, o.attempts
				""")
				.param("limit", limit)
				.param("leaseMillis", leaseMillis)
				.param("token", token)
				.query((rs, row) -> new Claim(rs.getObject("event_id", UUID.class),
						rs.getObject("aggregate_id", UUID.class), rs.getString("payload"),
						rs.getInt("attempts"), token))
				.list();
	}

	boolean published(Claim claim) {
		return jdbc.sql("""
				UPDATE outbox_events SET published_at = clock_timestamp(), lease_token = NULL, lease_until = NULL,
					last_error = NULL
				WHERE event_id = :id AND lease_token = :token
				""")
				.param("id", claim.eventId())
				.param("token", claim.token())
				.update() == 1;
	}

	boolean failed(Claim claim, String reason, long delayMillis, boolean terminal) {
		return jdbc.sql("""
				UPDATE outbox_events SET failed_at = CASE WHEN :terminal THEN clock_timestamp() END,
					next_attempt_at = clock_timestamp() + :delayMillis * interval '1 millisecond',
					lease_token = NULL, lease_until = NULL, last_error = :reason
				WHERE event_id = :id AND lease_token = :token
				""")
				.param("terminal", terminal)
				.param("delayMillis", delayMillis)
				.param("reason", reason)
				.param("id", claim.eventId())
				.param("token", claim.token())
				.update() == 1;
	}

	record Claim(UUID eventId, UUID aggregateId, String payload, int attempts, UUID token) { }
}
