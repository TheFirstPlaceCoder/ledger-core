package io.ledgercore.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ledgercore.application.LedgerEvent;
import io.ledgercore.application.LedgerStore;
import io.ledgercore.application.RequestKey;
import io.ledgercore.domain.Account;
import io.ledgercore.domain.Currency;
import io.ledgercore.domain.Entry;
import io.ledgercore.domain.Hold;
import io.ledgercore.domain.Journal;
import io.ledgercore.domain.LedgerException;
import io.ledgercore.domain.Money;
import io.ledgercore.domain.Side;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static io.ledgercore.domain.LedgerException.Code.IDEMPOTENCY_CONFLICT;
import static io.ledgercore.domain.LedgerException.Code.NOT_FOUND;

/** PostgreSQL implementation of the ledger's transactional persistence port */
@Repository
public class PostgresLedgerStore implements LedgerStore {
	private static final String ACCOUNT = """
			SELECT id, currency, type, status, posted_minor, held_minor FROM accounts WHERE id = :id
			""";

	private static final String HOLD = """
			SELECT id, account_id, owner, currency, amount_minor, expires_at, status, capture_id
			FROM holds WHERE id = :id
			""";

	private static final String IDEMPOTENCY = """
			WHERE client_scope = :scope AND operation = :operation AND key = :key
			""";

	private final JdbcClient jdbc;
	private final ObjectMapper json;

	/**
	 * Creates an adapter using the application's JDBC client and JSON codec
	 *
	 * @param jdbc transaction-aware client
	 * @param json codec for response snapshots and event envelopes
	 */
	public PostgresLedgerStore(JdbcClient jdbc, ObjectMapper json) {
		this.jdbc = jdbc;
		this.json = json;
	}

	@Override
	public void create(Account account) {
		jdbc.sql("INSERT INTO accounts(id, currency, type, status) VALUES (:id, :currency, 'WALLET', 'ACTIVE')")
				.param("id", account.id()).param("currency", account.posted().currency().name()).update();
	}

	@Override
	public Optional<Account> account(UUID id) {
		return jdbc.sql(ACCOUNT).param("id", id).query(PostgresLedgerStore::mapAccount).optional();
	}

	@Override
	public UUID clearingId(Currency currency) {
		return jdbc.sql("SELECT id FROM accounts WHERE type = 'CLEARING' AND currency = :currency")
				.param("currency", currency.name()).query(UUID.class).single();
	}

	@Override
	public Account lockAccount(UUID id) {
		return jdbc.sql(ACCOUNT + " FOR UPDATE").param("id", id).query(PostgresLedgerStore::mapAccount).optional()
				.orElseThrow(() -> new LedgerException(NOT_FOUND, "Account was not found."));
	}

	@Override
	public void project(Account account) {
		jdbc.sql("UPDATE accounts SET posted_minor = :posted, held_minor = :held WHERE id = :id")
				.param("posted", account.posted().minor()).param("held", account.heldMinor())
				.param("id", account.id()).update();
	}

	@Override
	public Optional<Journal> journal(UUID id) {
		return jdbc.sql("SELECT id, type, occurred_at, request_id, reverses FROM journals WHERE id = :id AND sealed")
				.param("id", id)
				.query((rs, row) -> new JournalHeader(
						Journal.Type.valueOf(rs.getString("type")), instant(rs, "occurred_at"),
						uuid(rs, "request_id"), uuid(rs, "reverses")))
				.optional()
				.map(header -> new Journal(id, header.type(), header.occurredAt(), header.requestId(),
						header.reverses(), jdbc.sql("""
								SELECT account_id, currency, side, amount_minor FROM entries
								WHERE journal_id = :id ORDER BY sequence
								""").param("id", id).query(PostgresLedgerStore::mapEntry).list()));
	}

	@Override
	public List<Posting> history(UUID accountId, Long before, int limit) {
		String bound = before == null ? "" : " AND sequence < :before";
		JdbcClient.StatementSpec statement = jdbc.sql("""
				SELECT sequence, journal_id, account_id, currency, side, amount_minor FROM entries
				WHERE account_id = :account
				""" + bound + " ORDER BY sequence DESC LIMIT :limit")
				.param("account", accountId)
				.param("limit", limit);

		if (before != null) {
			statement.param("before", before);
		}

		return statement
				.query((rs, row) -> new Posting(rs.getLong("sequence"), uuid(rs, "journal_id"), mapEntry(rs, row)))
				.list();
	}

	@Override
	public boolean hasReversal(UUID id) {
		return jdbc.sql("SELECT EXISTS (SELECT 1 FROM journals WHERE reverses = :id)")
				.param("id", id).query(Boolean.class).single();
	}

	@Override
	public void append(Journal journal) {
		jdbc.sql("""
				INSERT INTO journals(id, type, occurred_at, request_id, reverses)
				VALUES (:id, :type, :time, :request, :reverses)
				""")
				.param("id", journal.id())
				.param("type", journal.type().name())
				.param("time", timestamp(journal.occurredAt()))
				.param("request", journal.requestId())
				.param("reverses", journal.reverses())
				.update();

		for (Entry entry : journal.entries()) {
			jdbc.sql("""
					INSERT INTO entries(journal_id, account_id, currency, side, amount_minor)
					VALUES (:journal, :account, :currency, :side, :amount)
					""")
					.param("journal", journal.id())
					.param("account", entry.accountId())
					.param("currency", entry.amount().currency().name())
					.param("side", entry.side().name())
					.param("amount", entry.amount().minor())
					.update();
		}

		jdbc.sql("UPDATE journals SET sealed = true WHERE id = :id").param("id", journal.id()).update();
	}

	@Override
	public void insert(Hold hold) {
		jdbc.sql("""
				INSERT INTO holds(id, account_id, owner, currency, amount_minor, expires_at)
				VALUES (:id, :account, :owner, :currency, :amount, :expires)
				""").param("id", hold.id()).param("account", hold.accountId()).param("owner", hold.owner())
				.param("currency", hold.amount().currency().name()).param("amount", hold.amount().minor())
				.param("expires", timestamp(hold.expiresAt())).update();
	}

	@Override
	public Optional<Hold> hold(UUID id) {
		return jdbc.sql(HOLD).param("id", id).query(PostgresLedgerStore::mapHold).optional();
	}

	@Override
	public Hold lockHold(UUID id) {
		return jdbc.sql(HOLD + " FOR UPDATE").param("id", id).query(PostgresLedgerStore::mapHold).optional()
				.orElseThrow(() -> new LedgerException(NOT_FOUND, "Hold was not found."));
	}

	@Override
	public void finish(Hold hold) {
		jdbc.sql("UPDATE holds SET status = :status, capture_id = :capture WHERE id = :id")
				.param("status", hold.status().name()).param("capture", hold.captureId())
				.param("id", hold.id()).update();
	}

	@Override
	public List<UUID> due(Instant now, int limit) {
		return jdbc.sql("""
				SELECT id FROM holds WHERE status = 'ACTIVE' AND expires_at <= :now
				ORDER BY expires_at, id LIMIT :limit
				""").param("now", timestamp(now)).param("limit", limit).query(UUID.class).list();
	}

	@Override
	public List<Mismatch> reconcile() {
		return jdbc.sql("""
				WITH posted AS (
				  SELECT e.account_id,
					  sum(CASE WHEN (a.type = 'WALLET' AND e.side = 'CREDIT')
						  OR (a.type = 'CLEARING' AND e.side = 'DEBIT')
						  THEN e.amount_minor ELSE -e.amount_minor END) AS minor
				  FROM entries e JOIN accounts a ON a.id = e.account_id GROUP BY e.account_id
				), reserved AS (
				  SELECT account_id, sum(reserved_minor) AS minor
				  FROM holds WHERE status = 'ACTIVE' GROUP BY account_id
				)
				SELECT a.id, a.currency, a.posted_minor, a.held_minor,
					coalesce(p.minor, 0) AS journal_minor, coalesce(r.minor, 0) AS holds_minor
				FROM accounts a LEFT JOIN posted p ON p.account_id = a.id
				LEFT JOIN reserved r ON r.account_id = a.id
				WHERE a.posted_minor <> coalesce(p.minor, 0) OR a.held_minor <> coalesce(r.minor, 0)
				ORDER BY a.id
				""").query((rs, row) -> new Mismatch(uuid(rs, "id"), currency(rs),
						rs.getLong("posted_minor"), rs.getBigDecimal("journal_minor").toBigIntegerExact(),
						rs.getLong("held_minor"), rs.getBigDecimal("holds_minor").toBigIntegerExact())).list();
	}

	@Override
	public <T> T once(RequestKey key, String operation, byte[] hash, Class<T> responseType, Supplier<T> action) {
		int inserted = keyParams("""
				INSERT INTO idempotency_records(client_scope, operation, key, request_hash)
				VALUES (:scope, :operation, :key, :hash)
				ON CONFLICT (client_scope, operation, key) DO NOTHING
				""", key, operation).param("hash", hash).update();

		if (inserted == 0) {
			// Отдельный SELECT берёт свежий снимок после ожидания коммита по уникальному ключу
			return keyParams("SELECT request_hash, result::text FROM idempotency_records " + IDEMPOTENCY,
					key, operation).query((rs, row) -> {
						if (!Arrays.equals(hash, rs.getBytes("request_hash"))) {
							throw new LedgerException(IDEMPOTENCY_CONFLICT,
									"Idempotency-Key was already used with different input.");
						}

						return decode(rs.getString("result"), responseType);
					}).single();
		}

		T result = action.get();

		keyParams("UPDATE idempotency_records SET result = CAST(:result AS jsonb) " + IDEMPOTENCY, key, operation)
				.param("result", encode(result)).update();

		return result;
	}

	@Override
	public void enqueue(LedgerEvent event) {
		jdbc.sql("""
				INSERT INTO outbox_events(event_id, aggregate_id, event_type, schema_version, occurred_at, payload,
					next_attempt_at)
				VALUES (:eventId, :aggregateId, :type, :version, :time, CAST(:payload AS jsonb), clock_timestamp())
				""").param("eventId", event.eventId()).param("aggregateId", event.aggregateId())
				.param("type", event.eventType().name()).param("version", event.schemaVersion())
				.param("time", timestamp(event.occurredAt())).param("payload", encode(event)).update();
	}

	private JdbcClient.StatementSpec keyParams(String sql, RequestKey key, String operation) {
		return jdbc.sql(sql).param("scope", key.scope()).param("operation", operation).param("key", key.value());
	}

	private String encode(Object value) {
		try {
			return json.writeValueAsString(value);
		} catch (JsonProcessingException exception) {
			throw new IllegalStateException("Could not encode a ledger snapshot", exception);
		}
	}

	private <T> T decode(String value, Class<T> type) {
		try {
			return json.readValue(value, type);
		} catch (JsonProcessingException exception) {
			throw new IllegalStateException("Could not decode a ledger snapshot", exception);
		}
	}

	private static Account mapAccount(ResultSet rs, int row) throws SQLException {
		return new Account(uuid(rs, "id"), Account.Type.valueOf(rs.getString("type")),
				Account.Status.valueOf(rs.getString("status")), new Money(currency(rs), rs.getLong("posted_minor")),
				rs.getLong("held_minor"));
	}

	private static Entry mapEntry(ResultSet rs, int row) throws SQLException {
		return new Entry(uuid(rs, "account_id"), Side.valueOf(rs.getString("side")),
				new Money(currency(rs), rs.getLong("amount_minor")));
	}

	private static Hold mapHold(ResultSet rs, int row) throws SQLException {
		return new Hold(uuid(rs, "id"), uuid(rs, "account_id"), rs.getString("owner"),
				new Money(currency(rs), rs.getLong("amount_minor")), instant(rs, "expires_at"),
				Hold.Status.valueOf(rs.getString("status")), uuid(rs, "capture_id"));
	}

	static OffsetDateTime timestamp(Instant instant) {
		return instant.atOffset(ZoneOffset.UTC);
	}

	static Instant instant(ResultSet rs, String column) throws SQLException {
		return rs.getObject(column, OffsetDateTime.class).toInstant();
	}

	private static UUID uuid(ResultSet rs, String column) throws SQLException {
		return rs.getObject(column, UUID.class);
	}

	private static Currency currency(ResultSet rs) throws SQLException {
		return Currency.valueOf(rs.getString("currency"));
	}

	private record JournalHeader(Journal.Type type, Instant occurredAt, UUID requestId, UUID reverses) { }
}
