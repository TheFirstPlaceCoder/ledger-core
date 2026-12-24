package io.ledgercore.testing;

import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;

import io.ledgercore.api.LedgerCoreApplication;
import io.ledgercore.application.LedgerService;
import io.ledgercore.application.RequestKey;
import io.ledgercore.domain.Currency;
import io.ledgercore.domain.Hold;
import io.ledgercore.domain.Journal;
import io.ledgercore.domain.LedgerException;
import io.ledgercore.domain.Money;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import static io.ledgercore.domain.Currency.EUR;
import static io.ledgercore.domain.Currency.USD;
import static io.ledgercore.domain.LedgerException.Code.INSUFFICIENT_FUNDS;
import static io.ledgercore.domain.LedgerException.Code.INVALID_REQUEST;
import static io.ledgercore.domain.LedgerException.Code.NOT_FOUND;
import static io.ledgercore.domain.LedgerException.Code.STATE_CONFLICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.catchThrowable;

@SpringBootTest(classes = {LedgerCoreApplication.class, TestClock.Config.class},
		webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "ledger.audit.enabled=false")
class LedgerPostgresIT {
	@Autowired
	private LedgerService ledger;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private TransactionTemplate transaction;

	@Autowired
	private TestClock clock;

	@Autowired
	private Flyway flyway;

	@DynamicPropertySource
	static void data(DynamicPropertyRegistry registry) {
		TestServices.register(registry, "postgres_it");
	}

	@BeforeEach
	void resetTime() {
		clock.reset();
	}

	@Test
	void shouldMigrateCleanlyAndValidateAnAlreadyMigratedDatabase() {
		assertThat(flyway.info().current().getVersion().toString()).isEqualTo("1");
		flyway.validate();
		assertThat(flyway.migrate().migrationsExecuted).isZero();
		assertThat(jdbc.sql("SELECT count(*) FROM accounts WHERE type = 'CLEARING'").query(Integer.class).single())
				.isEqualTo(Currency.values().length);
	}

	@Test
	void shouldRequireSealedBalancedJournalsAtCommitAndRejectInvalidReversals() {
		UUID usd = wallet(USD);
		UUID eur = wallet(EUR);
		UUID invalid = UUID.randomUUID();

		assertSqlState("23514", () -> transaction.executeWithoutResult(status -> {
			rawJournal(invalid, "TRANSFER", null);
			rawEntry(invalid, usd, USD, "DEBIT", 5);
			rawEntry(invalid, eur, EUR, "CREDIT", 5);
			seal(invalid);
		}));

		assertSqlState("23514", () -> transaction.executeWithoutResult(status -> rawJournal(invalid, "TRANSFER", null)));

		assertThat(count("SELECT count(*) FROM journals WHERE id = :id", invalid)).isZero();
		UUID source = wallet(USD);

		Journal original = fund(source, 100);

		assertSqlState("23514", () -> transaction.executeWithoutResult(status -> {
			rawJournal(invalid, "REVERSAL", original.id());
			original.entries().forEach(entry -> rawEntry(invalid, entry.accountId(), USD,
					entry.side().opposite().name(), 99));
			seal(invalid);
		}));
		assertThat(ledger.reconcile()).isEmpty();
	}

	@Test
	void shouldEnforceForeignKeysChecksAndAppendOnlyStorage() {
		UUID wallet = wallet(USD);
		UUID invalid = UUID.randomUUID();
		assertSqlState("23503", () -> transaction.executeWithoutResult(status -> {
			rawJournal(invalid, "TRANSFER", null);
			rawEntry(invalid, wallet, EUR, "DEBIT", 1);
		}));

		assertSqlState("23514", () -> transaction.executeWithoutResult(status -> {
			rawJournal(invalid, "TRANSFER", null);
			rawEntry(invalid, wallet, USD, "DEBIT", 0);
		}));
		assertSqlState("23514", () -> jdbc.sql("UPDATE accounts SET posted_minor = -1 WHERE id = :id")
				.param("id", wallet).update());

		Journal original = fund(wallet, 10);
		assertSqlState("23514", () -> rawEntry(original.id(), wallet, USD, "DEBIT", 10));
		assertSqlState("23514", () -> jdbc.sql("UPDATE journals SET sealed = false WHERE id = :id")
				.param("id", original.id()).update());
		assertSqlState("23514", () -> jdbc.sql("DELETE FROM entries WHERE journal_id = :id")
				.param("id", original.id()).update());
		assertSqlState("23514", () -> jdbc.sql("TRUNCATE entries").update());
		Journal reversed = ledger.reverse(key(), UUID.randomUUID(), original.id());
		assertSqlState("23505", () -> transaction.executeWithoutResult(status ->
				rawJournal(invalid, "REVERSAL", original.id())));
		assertThat(ledger.journal(reversed.id()).reverses()).isEqualTo(original.id());
		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> ledger.reverse(key(), UUID.randomUUID(), reversed.id()))
				.extracting(LedgerException::code).isEqualTo(STATE_CONFLICT);
	}

	@Test
	void shouldRollBackJournalProjectionOutboxAndIdempotencyWhenProjectionFails() {
		UUID source = wallet(USD);
		UUID target = wallet(USD);
		fund(source, 100);
		RequestKey key = key();
		UUID correlation = UUID.randomUUID();
		jdbc.sql("ALTER TABLE accounts ADD CONSTRAINT test_projection_failure CHECK (id <> '" + target
				+ "' OR posted_minor = 0)").update();
		try {
			assertSqlState("23514", () -> ledger.transfer(key, correlation, source, target, Money.positive(USD, 70)));

			assertThat(count("SELECT count(*) FROM journals WHERE request_id = :id", correlation)).isZero();
			assertThat(count("SELECT count(*) FROM outbox_events WHERE payload->'data'->>'requestId' = :text",
					"text", correlation.toString())).isZero();
			assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = :key", "key", key.value())).isZero();

			assertThat(ledger.wallet(source).posted().minor()).isEqualTo(100);
			assertThat(ledger.wallet(target).posted().minor()).isZero();
		} finally {
			jdbc.sql("ALTER TABLE accounts DROP CONSTRAINT test_projection_failure").update();
		}

		Journal journal = ledger.transfer(key, correlation, source, target, Money.positive(USD, 70));
		assertThat(ledger.transfer(key, UUID.randomUUID(), source, target, Money.positive(USD, 70))).isEqualTo(journal);
		assertThat(ledger.reconcile()).isEmpty();
	}

	@Test
	void shouldApplyFullCaptureReleaseAndExpiryWithControlledTime() {
		UUID source = wallet(USD);
		UUID target = wallet(USD);
		UUID foreign = wallet(EUR);
		fund(source, 100);

		Hold reserved = ledger.place(key(), UUID.randomUUID(), source, Money.positive(USD, 20), clock.instant().plusSeconds(5));
		assertThat(ledger.wallet(source).availableMinor()).isEqualTo(80);
		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> ledger.capture(key(), UUID.randomUUID(), reserved.id(), foreign))
				.extracting(LedgerException::code).isEqualTo(INVALID_REQUEST);
		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> ledger.hold(reserved.id(), "different-client"))
				.extracting(LedgerException::code).isEqualTo(NOT_FOUND);

		Hold captured = ledger.capture(key(), UUID.randomUUID(), reserved.id(), target);
		assertThat(captured.status()).isEqualTo(Hold.Status.CAPTURED);
		assertThat(ledger.journal(captured.captureId()).type()).isEqualTo(Journal.Type.CAPTURE);

		Hold second = ledger.place(key(), UUID.randomUUID(), source, Money.positive(USD, 10), clock.instant().plusSeconds(5));
		assertThat(ledger.release(key(), UUID.randomUUID(), second.id()).status()).isEqualTo(Hold.Status.RELEASED);

		Hold expiring = ledger.place(key(), UUID.randomUUID(), source, Money.positive(USD, 5), clock.instant().plusSeconds(5));
		assertThat(ledger.expire(expiring.id())).isFalse();

		clock.advance(Duration.ofSeconds(5));
		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> ledger.capture(key(), UUID.randomUUID(), expiring.id(), target))
				.extracting(LedgerException::code).isEqualTo(STATE_CONFLICT);

		assertThat(ledger.expiryCandidates(20)).contains(expiring.id()).doesNotContain(reserved.id(), second.id());
		assertThat(ledger.expire(expiring.id())).isTrue();
		assertThat(ledger.expire(expiring.id())).isFalse();

		assertThat(ledger.wallet(source).posted().minor()).isEqualTo(80);
		assertThat(ledger.wallet(target).posted().minor()).isEqualTo(20);
		assertThat(ledger.wallet(source).heldMinor()).isZero();
		assertThat(ledger.reconcile()).isEmpty();
	}

	@Test
	void shouldPreventReversalWhenOriginalCreditCannotCoverAFullDebit() {
		UUID source = wallet(USD);
		UUID target = wallet(USD);
		fund(source, 100);

		Journal posted = ledger.transfer(key(), UUID.randomUUID(), source, target, Money.positive(USD, 30));

		Hold reserved = ledger.place(key(), UUID.randomUUID(), target, Money.positive(USD, 1), clock.instant().plusSeconds(5));
		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> ledger.reverse(key(), UUID.randomUUID(), posted.id()))
				.extracting(LedgerException::code).isEqualTo(INSUFFICIENT_FUNDS);
		ledger.release(key(), UUID.randomUUID(), reserved.id());
		assertThat(ledger.reverse(key(), UUID.randomUUID(), posted.id()).reverses()).isEqualTo(posted.id());

		assertThat(ledger.wallet(source).posted().minor()).isEqualTo(100);
		assertThat(ledger.wallet(target).posted().minor()).isZero();
	}

	@Test
	void shouldDiagnoseProjectionDriftWithoutRepairingIt() {
		UUID wallet = wallet(USD);
		fund(wallet, 100);
		jdbc.sql("UPDATE accounts SET posted_minor = 101, held_minor = 1 WHERE id = :id").param("id", wallet).update();
		try {
			var mismatches = ledger.reconcile();
			assertThat(mismatches).hasSize(1);
			assertThat(mismatches.getFirst().accountId()).isEqualTo(wallet);
			assertThat(mismatches.getFirst().journalMinor()).isEqualTo(100);
			assertThat(mismatches.getFirst().activeHoldsMinor()).isZero();
			assertThat(ledger.wallet(wallet).posted().minor()).isEqualTo(101);
			assertThat(ledger.wallet(wallet).heldMinor()).isEqualTo(1);
		} finally {
			jdbc.sql("UPDATE accounts SET posted_minor = 100, held_minor = 0 WHERE id = :id").param("id", wallet).update();
		}
	}

	private UUID wallet(Currency currency) {
		return ledger.createWallet(currency).id();
	}

	private Journal fund(UUID wallet, long amount) {
		return ledger.fund(key(), UUID.randomUUID(), wallet, Money.positive(USD, amount));
	}

	private RequestKey key() {
		return new RequestKey("test", UUID.randomUUID().toString());
	}

	private int count(String sql, UUID id) {
		return count(sql, "id", id);
	}

	private int count(String sql, String name, Object value) {
		return jdbc.sql(sql).param(name, value).query(Integer.class).single();
	}

	private void rawJournal(UUID journal, String type, UUID reverses) {
		jdbc.sql("""
				INSERT INTO journals(id, type, occurred_at, request_id, reverses)
				VALUES (:id, :type, :time, :request, :reverses)
				""").param("id", journal).param("type", type).param("time", OffsetDateTime.now())
				.param("request", UUID.randomUUID()).param("reverses", reverses).update();
	}

	private void rawEntry(UUID journal, UUID account, Currency currency, String side, long amount) {
		jdbc.sql("""
				INSERT INTO entries(journal_id, account_id, currency, side, amount_minor)
				VALUES (:journal, :account, :currency, :side, :amount)
				""").param("journal", journal).param("account", account).param("currency", currency.name())
				.param("side", side).param("amount", amount).update();
	}

	private void seal(UUID journal) {
		jdbc.sql("UPDATE journals SET sealed = true WHERE id = :id").param("id", journal).update();
	}

	private static void assertSqlState(String expected, Runnable action) {
		Throwable failure = catchThrowable(action::run);
		assertThat(failure).isNotNull();

		while (failure != null && !(failure instanceof SQLException)) {
			failure = failure.getCause();
		}

		assertThat(failure).isInstanceOfSatisfying(SQLException.class,
				exception -> assertThat(exception.getSQLState()).isEqualTo(expected));
	}
}
