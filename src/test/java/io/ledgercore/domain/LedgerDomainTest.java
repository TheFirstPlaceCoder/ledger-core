package io.ledgercore.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.ledgercore.domain.Currency.EUR;
import static io.ledgercore.domain.Currency.USD;
import static io.ledgercore.domain.LedgerException.Code.INSUFFICIENT_FUNDS;
import static io.ledgercore.domain.LedgerException.Code.INVALID_REQUEST;
import static io.ledgercore.domain.LedgerException.Code.STATE_CONFLICT;
import static io.ledgercore.domain.Side.CREDIT;
import static io.ledgercore.domain.Side.DEBIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class LedgerDomainTest {
	private static final UUID FIRST = UUID.randomUUID();
	private static final UUID SECOND = UUID.randomUUID();
	private static final UUID REQUEST = UUID.randomUUID();
	private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

	@ParameterizedTest
	@ValueSource(longs = {0, -1, Long.MIN_VALUE, Long.MAX_VALUE})
	void shouldRejectInvalidPositiveAmounts(long minor) {
		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> Money.positive(USD, minor))
				.extracting(LedgerException::code).isEqualTo(INVALID_REQUEST);
	}

	@Test
	void shouldApplyExactBoundsAndCurrencyChecks() {
		Money limit = new Money(USD, Money.MAX_MINOR);
		Money floor = new Money(USD, -Money.MAX_MINOR);
		Money one = Money.positive(USD, 1);

		assertThat(limit.add(floor).minor()).isZero();
		assertThat(one.subtract(one).minor()).isZero();

		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> limit.add(one));
		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> floor.subtract(one));
		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> one.subtract(new Money(EUR, 1)));

		assertThat(Currency.JPY.scale()).isZero();
		assertThat(Currency.KWD.scale()).isEqualTo(3);
	}

	@Test
	void shouldPostUsingNormalSideAndPreserveReservedFunds() {
		Account wallet = wallet(Account.Status.ACTIVE, 50, 20);
		Account clearing = new Account(FIRST, Account.Type.CLEARING, Account.Status.ACTIVE, new Money(USD, 50), 0);

		assertThat(wallet.availableMinor()).isEqualTo(30);

		assertThat(wallet.post(entry(FIRST, CREDIT, USD, 20)).posted().minor()).isEqualTo(70);
		assertThat(wallet.post(entry(FIRST, DEBIT, USD, 30)).availableMinor()).isZero();
		assertThat(clearing.post(entry(FIRST, DEBIT, USD, 20)).posted().minor()).isEqualTo(70);
		assertThat(clearing.post(entry(FIRST, CREDIT, USD, 70)).posted().minor()).isEqualTo(-20);

		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> wallet.post(entry(FIRST, DEBIT, USD, 31)))
				.extracting(LedgerException::code).isEqualTo(INSUFFICIENT_FUNDS);

		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> wallet.post(entry(SECOND, DEBIT, USD, 1)))
				.extracting(LedgerException::code).isEqualTo(INVALID_REQUEST);
		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> clearing.requireWallet(USD))
				.extracting(LedgerException::code).isEqualTo(INVALID_REQUEST);
	}

	@Test
	void shouldAllowReservationReleaseForFrozenWallet() {
		Account wallet = wallet(Account.Status.ACTIVE, 100, 20);
		Account frozen = wallet(Account.Status.FROZEN, 100, 20);
		assertThat(wallet.reserve(new Money(USD, 30)).heldMinor()).isEqualTo(50);
		assertThat(frozen.unreserve(new Money(USD, 20)).heldMinor()).isZero();
		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> frozen.reserve(new Money(USD, 1)))
				.extracting(LedgerException::code).isEqualTo(STATE_CONFLICT);
		assertThatIllegalStateException().isThrownBy(() -> frozen.unreserve(new Money(USD, 21)));
	}

	@Test
	void shouldBalanceEachCurrencyAndCopyEntries() {
		List<Entry> source = new ArrayList<>(List.of(entry(FIRST, DEBIT, USD, 7), entry(SECOND, CREDIT, USD, 7),
				entry(FIRST, DEBIT, EUR, 3), entry(SECOND, CREDIT, EUR, 3)));
		Journal journal = journal(source);

		source.clear();

		assertThat(journal.entries()).hasSize(4);
		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> journal(List.of(entry(FIRST, DEBIT, USD, 7), entry(SECOND, CREDIT, EUR, 7))));
		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> journal(List.of(entry(FIRST, DEBIT, USD, 7))));
	}

	@Test
	void shouldRejectInconsistentReversalLinksAndReverseEveryEntry() {
		List<Entry> entries = List.of(entry(FIRST, DEBIT, USD, 7), entry(SECOND, CREDIT, USD, 7));
		Journal source = journal(entries);
		UUID reversalId = UUID.randomUUID();

		Journal reversal = source.reverse(reversalId, NOW, REQUEST);

		assertThat(reversal.reverses()).isEqualTo(source.id());
		assertThat(reversal.entries()).containsExactly(entry(FIRST, CREDIT, USD, 7), entry(SECOND, DEBIT, USD, 7));
		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> reversal.reverse(source.id(), NOW, REQUEST))
				.extracting(LedgerException::code).isEqualTo(STATE_CONFLICT);
		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> new Journal(reversalId, Journal.Type.REVERSAL, NOW, REQUEST, null, entries));
		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> new Journal(reversalId, Journal.Type.TRANSFER, NOW, REQUEST, source.id(), entries));
		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> new Journal(reversalId, Journal.Type.REVERSAL, NOW, REQUEST, reversalId, entries));
	}

	@Test
	void shouldOnlyAllowOneHoldTransitionAndEnforceTheExclusiveDeadline() {
		Instant expires = NOW.plusSeconds(1);
		UUID captureId = UUID.randomUUID();
		Hold active = new Hold(UUID.randomUUID(), FIRST, "test", new Money(USD, 10), expires, Hold.Status.ACTIVE, null);
		assertThat(active.remainingMinor()).isEqualTo(10);
		assertThat(active.isDue(NOW)).isFalse();
		assertThat(active.finish(Hold.Status.RELEASED, NOW, null).remainingMinor()).isZero();

		Hold captured = active.finish(Hold.Status.CAPTURED, NOW, captureId);
		assertThat(captured.captureId()).isEqualTo(captureId);
		assertThat(captured.isDue(expires)).isFalse();
		assertThat(active.finish(Hold.Status.EXPIRED, expires, null).status()).isEqualTo(Hold.Status.EXPIRED);

		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> active.finish(Hold.Status.EXPIRED, NOW, null));
		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> active.finish(Hold.Status.CAPTURED, expires, captureId));
		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> active.finish(Hold.Status.CAPTURED, NOW, null));
		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> active.finish(Hold.Status.ACTIVE, NOW, null));
		assertThatExceptionOfType(LedgerException.class)
				.isThrownBy(() -> captured.finish(Hold.Status.RELEASED, NOW, null));
	}

	private static Account wallet(Account.Status status, long posted, long held) {
		return new Account(FIRST, Account.Type.WALLET, status, new Money(USD, posted), held);
	}

	private static Entry entry(UUID account, Side side, Currency currency, long amount) {
		return new Entry(account, side, new Money(currency, amount));
	}

	private static Journal journal(List<Entry> entries) {
		return new Journal(UUID.randomUUID(), Journal.Type.TRANSFER, NOW, REQUEST, null, entries);
	}
}
