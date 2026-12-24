package io.ledgercore.testing;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import io.ledgercore.api.LedgerCoreApplication;
import io.ledgercore.application.LedgerService;
import io.ledgercore.application.RequestKey;
import io.ledgercore.domain.Currency;
import io.ledgercore.domain.Hold;
import io.ledgercore.domain.Journal;
import io.ledgercore.domain.LedgerException;
import io.ledgercore.domain.Money;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static io.ledgercore.domain.Currency.EUR;
import static io.ledgercore.domain.Currency.USD;
import static io.ledgercore.domain.LedgerException.Code.IDEMPOTENCY_CONFLICT;
import static io.ledgercore.domain.LedgerException.Code.INSUFFICIENT_FUNDS;
import static io.ledgercore.domain.LedgerException.Code.STATE_CONFLICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

@SpringBootTest(classes = {LedgerCoreApplication.class, TestClock.Config.class},
		webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "ledger.audit.enabled=false")
class LedgerConcurrencyIT {
	private static final int CONCURRENT_DEBITS = 64;
	private static final long GENERATOR_SEED = 81037;

	@Autowired
	private LedgerService ledger;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private TestClock clock;

	@DynamicPropertySource
	static void data(DynamicPropertyRegistry registry) {
		TestServices.register(registry, "concurrency_it");
		registry.add("spring.datasource.hikari.connection-timeout", () -> 20_000);
	}

	@BeforeEach
	void resetClock() {
		clock.reset();
	}

	@Test
	void shouldAdmitExactlyTheAffordableNumberOfConcurrentDebits() throws Exception {
		UUID source = wallet(USD, 2000);
		UUID target = wallet(USD, 0);

		var outcomes = simultaneous(CONCURRENT_DEBITS, index -> {
			try {
				transfer(key(), source, target, USD, 100);
				return true;
			} catch (LedgerException exception) {
				assertThat(exception.code()).isEqualTo(INSUFFICIENT_FUNDS);
				return false;
			}
		});

		assertThat(outcomes).filteredOn(Boolean::booleanValue).hasSize(20);
		assertThat(ledger.wallet(source).availableMinor()).isZero();
		assertThat(ledger.wallet(target).posted().minor()).isEqualTo(2000);
		assertThat(ledger.history(target, null, 100).entries()).hasSize(20);
		assertThat(ledger.history(source, null, 100).entries()).hasSize(21);
		assertThat(ledger.reconcile()).isEmpty();
	}

	@Test
	void shouldPostOnlyOneJournalForConcurrentIdenticalRequests() throws Exception {
		UUID source = wallet(USD, 1000);
		UUID target = wallet(USD, 0);
		RequestKey key = key();

		var journals = simultaneous(40, index -> transfer(key, source, target, USD, 100));

		assertThat(journals).containsOnly(journals.getFirst());
		assertThat(ledger.history(target, null, 100).entries()).hasSize(1);
		assertThat(ledger.wallet(source).posted().minor()).isEqualTo(900);
		assertThat(ledger.wallet(target).posted().minor()).isEqualTo(100);
		assertThat(transfer(key, source, target, USD, 100)).isEqualTo(journals.getFirst());
		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> transfer(key, source, target, USD, 101))
				.extracting(LedgerException::code).isEqualTo(IDEMPOTENCY_CONFLICT);

		var independent = transfer(new RequestKey("other", key.value()), source, target, USD, 101);
		assertThat(independent.id()).isNotEqualTo(journals.getFirst().id());
		assertThat(ledger.reconcile()).isEmpty();
	}

	@Test
	void shouldCompleteOpposingTransfersUsingTheSameAccountLockOrder() throws Exception {
		UUID first = wallet(USD, 2000);
		UUID second = wallet(USD, 2000);

		var payments = simultaneous(60, index -> index % 2 == 0
				? transfer(key(), first, second, USD, 17) : transfer(key(), second, first, USD, 17));

		assertThat(payments).extracting(Journal::id).doesNotHaveDuplicates();
		assertThat(ledger.wallet(first).posted().minor()).isEqualTo(2000);
		assertThat(ledger.wallet(second).posted().minor()).isEqualTo(2000);
		assertThat(ledger.history(first, null, 100).entries()).hasSize(61);
		assertThat(ledger.reconcile()).isEmpty();
	}

	@Test
	void shouldAllowOnlyOneFullReversalUnderContention() throws Exception {
		UUID source = wallet(USD, 200);
		UUID target = wallet(USD, 0);
		Journal original = transfer(key(), source, target, USD, 100);

		var outcomes = simultaneous(30, index -> attempt(() -> ledger.reverse(key(), UUID.randomUUID(), original.id())));

		assertThat(outcomes).filteredOn("committed"::equals).hasSize(1);
		assertThat(ledger.history(target, null, 100).entries()).hasSize(2);
		assertThat(ledger.wallet(source).posted().minor()).isEqualTo(200);
		assertThat(ledger.wallet(target).posted().minor()).isZero();
		assertThat(ledger.reconcile()).isEmpty();
	}

	@Test
	void shouldSerializeCaptureReleaseAndExpiryAndRespectDueTime() throws Exception {
		UUID source = wallet(USD, 1000);
		UUID target = wallet(USD, 0);
		Hold before = place(source, USD, 100);

		var beforeOutcomes = contendForHold(before.id(), target);

		assertThat(beforeOutcomes).filteredOn("committed"::equals).hasSize(1);
		Hold beforeResult = ledger.hold(before.id(), "concurrency");
		assertThat(beforeResult.status()).isIn(Hold.Status.CAPTURED, Hold.Status.RELEASED);

		Hold due = place(source, USD, 100);
		clock.advance(Duration.ofSeconds(30));
		var dueOutcomes = contendForHold(due.id(), target);

		assertThat(dueOutcomes).filteredOn("expired"::equals).hasSize(1);
		assertThat(dueOutcomes).doesNotContain("committed");
		assertThat(ledger.hold(due.id(), "concurrency").status()).isEqualTo(Hold.Status.EXPIRED);

		assertThat(ledger.wallet(source).heldMinor()).isZero();
		assertThat(ledger.wallet(target).posted().minor()).isEqualTo(beforeResult.captureId() == null ? 0 : 100);
		assertThat(ledger.wallet(source).posted().minor() + ledger.wallet(target).posted().minor()).isEqualTo(1000);
		assertThat(ledger.reconcile()).isEmpty();
	}

	@Test
	void shouldConserveEachCurrencyAcrossGeneratedTransfersHoldsAndReversals() {
		Random random = new Random(GENERATOR_SEED);

		for (Currency currency : List.of(USD, EUR)) {
			List<UUID> wallets = List.of(wallet(currency, 150), wallet(currency, 100), wallet(currency, 0));
			List<Journal> journals = new ArrayList<>();
			List<Hold> holds = new ArrayList<>();

			for (int index = 0; index < 110; index++) {
				int first = random.nextInt(wallets.size());
				UUID source = wallets.get(first);
				UUID target = wallets.get((first + 1 + random.nextInt(wallets.size() - 1)) % wallets.size());
				long amount = 1 + random.nextInt(30);

				try {
					switch (random.nextInt(6)) {
						case 0 -> journals.add(transfer(key(), source, target, currency, amount));
						case 1 -> holds.add(place(source, currency, amount));
						case 2 -> {
							if (!holds.isEmpty()) {
								Hold hold = holds.remove(random.nextInt(holds.size()));
								ledger.release(key(), UUID.randomUUID(), hold.id());
							}
						}
						case 3 -> {
							if (!holds.isEmpty()) {
								Hold hold = holds.remove(random.nextInt(holds.size()));
								UUID destination = wallets.stream().filter(id -> !id.equals(hold.accountId()))
										.findFirst().orElseThrow();
								Hold captured = ledger.capture(key(), UUID.randomUUID(), hold.id(), destination);
								journals.add(ledger.journal(captured.captureId()));
							}
						}
						case 4 -> {
							if (!journals.isEmpty()) {
								ledger.reverse(key(), UUID.randomUUID(), journals.remove(random.nextInt(journals.size())).id());
							}
						}
						default -> {
							clock.advance(Duration.ofSeconds(5));
							ledger.expiryCandidates(100).forEach(ledger::expire);
						}
					}
				} catch (LedgerException exception) {
					assertThat(exception.code()).as("seed %s, currency %s, step %s", GENERATOR_SEED, currency, index)
							.isIn(INSUFFICIENT_FUNDS, STATE_CONFLICT);
				}

				var projections = wallets.stream().map(ledger::wallet).toList();
				assertThat(projections).allSatisfy(account -> assertThat(account.availableMinor()).isNotNegative());
				assertThat(projections.stream().mapToLong(account -> account.posted().minor()).sum()).isEqualTo(250);
			}
		}
		assertThat(ledger.reconcile()).isEmpty();
		assertThat(jdbc.sql("""
				SELECT currency FROM accounts GROUP BY currency
				HAVING sum(CASE WHEN type = 'WALLET' THEN posted_minor ELSE -posted_minor END) <> 0
				""").query(String.class).list()).isEmpty();
	}

	private List<String> contendForHold(UUID hold, UUID destination) throws Exception {
		return simultaneous(24, index -> switch (index % 3) {
			case 0 -> attempt(() -> ledger.capture(key(), UUID.randomUUID(), hold, destination));
			case 1 -> attempt(() -> ledger.release(key(), UUID.randomUUID(), hold));
			default -> ledger.expire(hold) ? "expired" : "ignored";
		});
	}

	private String attempt(Runnable operation) {
		try {
			operation.run();
			return "committed";
		} catch (LedgerException exception) {
			assertThat(exception.code()).isEqualTo(STATE_CONFLICT);
			return "conflict";
		}
	}

	private UUID wallet(Currency currency, long funding) {
		UUID id = ledger.createWallet(currency).id();
		if (funding > 0) {
			ledger.fund(key(), UUID.randomUUID(), id, Money.positive(currency, funding));
		}

		return id;
	}

	private Journal transfer(RequestKey key, UUID source, UUID target, Currency currency, long amount) {
		return ledger.transfer(key, UUID.randomUUID(), source, target, Money.positive(currency, amount));
	}

	private Hold place(UUID source, Currency currency, long amount) {
		return ledger.place(key(), UUID.randomUUID(), source, Money.positive(currency, amount),
				clock.instant().plusSeconds(30));
	}

	private RequestKey key() {
		return new RequestKey("concurrency", UUID.randomUUID().toString());
	}

	private static <T> List<T> simultaneous(int count, IntFunction<T> operation) throws Exception {
		CountDownLatch ready = new CountDownLatch(count);
		CountDownLatch start = new CountDownLatch(1);

		try (var executor = Executors.newFixedThreadPool(count)) {
			List<Future<T>> jobs = new ArrayList<>();
			try {
				for (int index = 0; index < count; index++) {
					int slot = index;
					jobs.add(executor.submit(() -> {
						ready.countDown();
						if (!start.await(10, TimeUnit.SECONDS)) {
							throw new IllegalStateException("Race start barrier timed out.");
						}
						return operation.apply(slot);
					}));
				}

				assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
				start.countDown();

				List<T> results = new ArrayList<>();
				for (Future<T> job : jobs) {
					results.add(job.get(45, TimeUnit.SECONDS));
				}

				return results;
			} finally {
				start.countDown();
				jobs.forEach(job -> job.cancel(true));
			}
		}
	}
}
