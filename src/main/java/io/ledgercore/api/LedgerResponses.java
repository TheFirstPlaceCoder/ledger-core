package io.ledgercore.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import io.ledgercore.application.LedgerService;
import io.ledgercore.domain.Account;
import io.ledgercore.domain.Currency;
import io.ledgercore.domain.Entry;
import io.ledgercore.domain.Hold;
import io.ledgercore.domain.Journal;
import io.ledgercore.domain.Side;

final class LedgerResponses {
	private LedgerResponses() { }

	record Wallet(UUID id, Currency currency, Account.Status status, long postedMinor, long heldMinor,
			long availableMinor) {
		static Wallet from(Account account) {
			return new Wallet(account.id(), account.posted().currency(), account.status(), account.posted().minor(),
					account.heldMinor(), account.availableMinor());
		}
	}

	record Posting(UUID accountId, Side side, long amountMinor, Currency currency) {
		static Posting from(Entry entry) {
			return new Posting(entry.accountId(), entry.side(), entry.amount().minor(), entry.amount().currency());
		}
	}

	record Transaction(UUID id, Journal.Type type, Instant occurredAt, UUID requestId, UUID reverses,
			List<Posting> entries) {
		static Transaction from(Journal journal) {
			return new Transaction(journal.id(), journal.type(), journal.occurredAt(), journal.requestId(),
					journal.reverses(), journal.entries().stream().map(Posting::from).toList());
		}
	}

	record HistoryItem(long sequence, UUID journalId, Side side, long amountMinor, Currency currency) { }

	record HistoryPage(List<HistoryItem> entries, Long nextBefore) {
		static HistoryPage from(LedgerService.History page) {
			return new HistoryPage(page.entries().stream().map(item -> new HistoryItem(item.sequence(),
					item.journalId(), item.entry().side(), item.entry().amount().minor(),
					item.entry().amount().currency())).toList(), page.nextBefore());
		}
	}

	record Reservation(UUID id, UUID accountId, Currency currency, long amountMinor, long remainingMinor,
			Hold.Status status, Instant expiresAt, UUID captureId) {
		static Reservation from(Hold hold) {
			return new Reservation(hold.id(), hold.accountId(), hold.amount().currency(), hold.amount().minor(),
					hold.remainingMinor(), hold.status(), hold.expiresAt(), hold.captureId());
		}
	}
}
