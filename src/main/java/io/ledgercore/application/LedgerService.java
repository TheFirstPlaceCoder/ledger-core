package io.ledgercore.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.ledgercore.domain.Account;
import io.ledgercore.domain.Currency;
import io.ledgercore.domain.Entry;
import io.ledgercore.domain.Hold;
import io.ledgercore.domain.Journal;
import io.ledgercore.domain.LedgerException;
import io.ledgercore.domain.Money;
import io.ledgercore.domain.Side;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static io.ledgercore.domain.LedgerException.Code.INVALID_REQUEST;
import static io.ledgercore.domain.LedgerException.Code.NOT_FOUND;
import static io.ledgercore.domain.LedgerException.Code.STATE_CONFLICT;

/** Coordinates ledger writes in explicit read-committed transactions */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class LedgerService {
	private static final int MAX_HISTORY_PAGE = 100;
	private static final Duration MAX_HOLD_DURATION = Duration.ofDays(30);

	private final LedgerStore store;
	private final Clock clock;

	/**
	 * Creates a ledger coordinator using the supplied database port and time source
	 *
	 * @param store transactional ledger data access
	 * @param clock wall clock for event times and hold expiry
	 */
	public LedgerService(LedgerStore store, Clock clock) {
		this.store = store;
		this.clock = clock;
	}

	/** Creates a new active wallet with a zero balance */
	public Account createWallet(Currency currency) {
		Account wallet = new Account(UUID.randomUUID(), Account.Type.WALLET, Account.Status.ACTIVE,
				new Money(currency, 0), 0);

		store.create(wallet);

		return wallet;
	}

	/** Returns a current wallet projection */
	@Transactional(readOnly = true)
	public Account wallet(UUID accountId) {
		return store.account(accountId).filter(account -> account.type() == Account.Type.WALLET)
				.orElseThrow(() -> missing("Wallet"));
	}

	/**
	 * Returns a wallet history page across requests using the last returned sequence as an exclusive bound
	 *
	 * @param accountId wallet identifier
	 * @param before exclusive sequence bound or null for the first page
	 * @param limit maximum entries, between one and one hundred
	 * @return descending entries and a cursor when more rows are available
	 */
	@Transactional(readOnly = true)
	public History history(UUID accountId, Long before, int limit) {
		if (limit < 1 || limit > MAX_HISTORY_PAGE || (before != null && before <= 0)) {
			throw new LedgerException(INVALID_REQUEST, "Invalid history cursor or page size.");
		}

		wallet(accountId);
		List<LedgerStore.Posting> rows = store.history(accountId, before, limit + 1);

		if (rows.size() <= limit) {
			return new History(rows, null);
		}

		return new History(rows.subList(0, limit), rows.get(limit - 1).sequence());
	}

	/** Returns a committed transaction with its ordered entries */
	@Transactional(readOnly = true)
	public Journal journal(UUID journalId) {
		return store.journal(journalId).orElseThrow(() -> missing("Transaction"));
	}

	/** Posts a credit to a wallet from the demo clearing asset */
	public Journal fund(RequestKey key, UUID requestId, UUID walletId, Money amount) {
		return store.once(key, "fundings", RequestHash.of(walletId, amount.currency(), amount.minor()),
				Journal.class, () -> {
					UUID clearing = store.clearingId(amount.currency());
					Map<UUID, Account> accounts = lockAccounts(List.of(clearing, walletId));

					accounts.get(walletId).requireWallet(amount.currency());

					return post(accounts, Journal.Type.FUNDING, requestId, clearing, walletId, amount);
				});
	}

	/** Transfers positive funds between distinct active wallets in the same currency */
	public Journal transfer(RequestKey key, UUID requestId, UUID source, UUID destination, Money amount) {
		return store.once(key, "transfers", RequestHash.of(source, destination, amount.currency(), amount.minor()),
				Journal.class, () -> {
					requireDistinct(source, destination);

					Map<UUID, Account> accounts = lockAccounts(List.of(source, destination));

					accounts.get(source).requireWallet(amount.currency());
					accounts.get(destination).requireWallet(amount.currency());

					return post(accounts, Journal.Type.TRANSFER, requestId, source, destination, amount);
				});
	}

	/** Posts one full reversal when its opposite debits are still covered */
	public Journal reverse(RequestKey key, UUID requestId, UUID journalId) {
		return store.once(key, "reversals", RequestHash.of(journalId), Journal.class, () -> {
			Journal original = journal(journalId);
			Map<UUID, Account> accounts = lockAccounts(original.entries().stream().map(Entry::accountId).toList());

			if (store.hasReversal(journalId)) {
				throw new LedgerException(STATE_CONFLICT, "Transaction already has a reversal.");
			}

			return persist(original.reverse(UUID.randomUUID(), now(), requestId), accounts);
		});
	}

	/** Returns a reservation belonging to the authenticated caller */
	@Transactional(readOnly = true)
	public Hold hold(UUID holdId, String scope) {
		return store.hold(holdId).filter(hold -> hold.owner().equals(scope)).orElseThrow(() -> missing("Hold"));
	}

	/** Places a full reservation until the exclusive expiry deadline */
	public Hold place(RequestKey key, UUID requestId, UUID walletId, Money amount, Instant expiresAt) {
		Instant deadline = expiresAt.truncatedTo(ChronoUnit.MILLIS);

		return store.once(key, "holds", RequestHash.of(walletId, amount.currency(), amount.minor(), deadline),
				Hold.class, () -> {
					Account wallet = store.lockAccount(walletId);
					Instant time = now();

					if (!deadline.isAfter(time) || deadline.isAfter(time.plus(MAX_HOLD_DURATION))) {
						throw new LedgerException(INVALID_REQUEST, "Expiry must be within the next 30 days.");
					}

					Account reserved = wallet.reserve(amount);
					Hold hold = new Hold(UUID.randomUUID(), walletId, key.scope(), amount, deadline,
							Hold.Status.ACTIVE, null);

					store.insert(hold);
					store.project(reserved);
					publishHold(hold, LedgerEvent.Type.HOLD_PLACED, time, requestId);

					return hold;
				});
	}

	/** Captures a reservation in full and posts it to a distinct wallet in the same currency */
	public Hold capture(RequestKey key, UUID requestId, UUID holdId, UUID destination) {
		return store.once(key, "captures", RequestHash.of(holdId, destination), Hold.class, () -> {
			Hold snapshot = hold(holdId, key.scope());
			UUID source = snapshot.accountId();
			requireDistinct(source, destination);

			Map<UUID, Account> accounts = lockAccounts(List.of(source, destination));
			Hold locked = store.lockHold(holdId);
			Instant time = now();
			UUID journalId = UUID.randomUUID();

			Hold captured = locked.finish(Hold.Status.CAPTURED, time, journalId);
			accounts.get(source).requireWallet(locked.amount().currency());
			accounts.get(destination).requireWallet(locked.amount().currency());

			accounts.put(source, accounts.get(source).unreserve(locked.amount()));
			persist(twoSided(journalId, Journal.Type.CAPTURE, requestId, source, destination, locked.amount(), time),
					accounts);
			store.finish(captured);
			publishHold(captured, LedgerEvent.Type.HOLD_CLOSED, time, requestId);

			return captured;
		});
	}

	/** Releases a reservation in full without modifying posted funds */
	public Hold release(RequestKey key, UUID requestId, UUID holdId) {
		return store.once(key, "releases", RequestHash.of(holdId), Hold.class, () -> {
			Hold snapshot = hold(holdId, key.scope());
			Account account = store.lockAccount(snapshot.accountId());
			Hold locked = store.lockHold(holdId);
			Instant time = now();

			return close(locked, account, Hold.Status.RELEASED, time, requestId);
		});
	}

	/** Returns a bounded batch of potentially expired reservation identifiers */
	@Transactional(readOnly = true)
	public List<UUID> expiryCandidates(int limit) {
		return store.due(now(), limit);
	}

	/** Expires one due hold after rechecking its state under the write locks */
	public boolean expire(UUID holdId) {
		Hold snapshot = store.hold(holdId).orElseThrow(() -> missing("Hold"));
		Account account = store.lockAccount(snapshot.accountId());
		Hold locked = store.lockHold(holdId);
		Instant time = now();

		if (!locked.isDue(time)) {
			return false;
		}

		close(locked, account, Hold.Status.EXPIRED, time, UUID.randomUUID());

		return true;
	}

	/** Compares posted and reserved projections to their source records without applying repairs */
	@Transactional(readOnly = true)
	public List<LedgerStore.Mismatch> reconcile() {
		return store.reconcile();
	}

	private Hold close(Hold hold, Account account, Hold.Status target, Instant time, UUID requestId) {
		Hold closed = hold.finish(target, time, null);

		store.project(account.unreserve(hold.amount()));
		store.finish(closed);
		publishHold(closed, LedgerEvent.Type.HOLD_CLOSED, time, requestId);

		return closed;
	}

	private Map<UUID, Account> lockAccounts(List<UUID> ids) {
		// Общий порядок блокировок не даёт встречным переводам удерживать по счёту и ждать друг друга
		Map<UUID, Account> locked = new LinkedHashMap<>();
		ids.stream().distinct().sorted().forEach(id -> locked.put(id, store.lockAccount(id)));

		return locked;
	}

	private Journal post(Map<UUID, Account> accounts, Journal.Type type, UUID requestId, UUID debit, UUID credit,
			Money amount) {
		return persist(twoSided(UUID.randomUUID(), type, requestId, debit, credit, amount, now()), accounts);
	}

	private Journal twoSided(UUID id, Journal.Type type, UUID requestId, UUID debit, UUID credit,
			Money amount, Instant time) {
		return new Journal(id, type, time, requestId, null,
				List.of(new Entry(debit, Side.DEBIT, amount), new Entry(credit, Side.CREDIT, amount)));
	}

	private Journal persist(Journal journal, Map<UUID, Account> accounts) {
		for (Entry entry : journal.entries()) {
			Account updated = accounts.get(entry.accountId()).post(entry);
			accounts.put(updated.id(), updated);
		}

		store.append(journal);
		accounts.values().forEach(store::project);

		Map<String, Object> data = new LinkedHashMap<>();
		data.put("journalType", journal.type());
		data.put("requestId", journal.requestId());

		if (journal.reverses() != null) {
			data.put("reverses", journal.reverses());
		}

		store.enqueue(LedgerEvent.create(journal.id(), LedgerEvent.Type.JOURNAL_POSTED, journal.occurredAt(), data));

		return journal;
	}

	private void publishHold(Hold hold, LedgerEvent.Type type, Instant time, UUID requestId) {
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("accountId", hold.accountId());
		data.put("status", hold.status());
		data.put("requestId", requestId);

		if (hold.captureId() != null) {
			data.put("captureId", hold.captureId());
		}

		store.enqueue(LedgerEvent.create(hold.id(), type, time, data));
	}

	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MILLIS);
	}

	private static void requireDistinct(UUID source, UUID destination) {
		if (source.equals(destination)) {
			throw new LedgerException(INVALID_REQUEST, "Source and destination must differ.");
		}
	}

	private static LedgerException missing(String resource) {
		return new LedgerException(NOT_FOUND, resource + " was not found.");
	}

	/**
	 * A wallet history page
	 *
	 * @param entries descending entries
	 * @param nextBefore exclusive bound for the next page or null
	 */
	public record History(List<LedgerStore.Posting> entries, Long nextBefore) {
		/** Copies the page contents */
		public History {
			entries = List.copyOf(entries);
		}
	}
}
