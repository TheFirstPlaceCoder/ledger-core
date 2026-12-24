package io.ledgercore.domain;

import java.math.BigInteger;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.ledgercore.domain.LedgerException.Code.INVALID_REQUEST;
import static io.ledgercore.domain.LedgerException.Code.STATE_CONFLICT;

/**
 * An immutable journal transaction balanced independently in each currency
 *
 * @param id journal identifier
 * @param type reason for the posting
 * @param occurredAt recorded operation time
 * @param requestId correlation identifier of the committing request
 * @param reverses original journal identifier for a full reversal
 * @param entries postings in journal order
 */
public record Journal(UUID id, Type type, Instant occurredAt, UUID requestId, UUID reverses,
		List<Entry> entries) {

	/** Reasons that generate posted accounting entries */
	public enum Type {
		/** Demo settlement funding */
		FUNDING,
		/** Transfer between wallets */
		TRANSFER,
		/** Settlement of a reservation */
		CAPTURE,
		/** Full reversal of a posted journal */
		REVERSAL
	}

	/** Copies the entries and validates balance, cardinality, and reversal linkage */
	public Journal {
		entries = List.copyOf(entries);
		if (entries.size() < 2 || (type == Type.REVERSAL) != (reverses != null) || id.equals(reverses)) {
			throw new LedgerException(INVALID_REQUEST, "Invalid journal structure.");
		}

		Map<Currency, BigInteger> netByCurrency = new EnumMap<>(Currency.class);
		for (Entry entry : entries) {
			BigInteger amount = BigInteger.valueOf(entry.amount().minor());
			netByCurrency.merge(entry.amount().currency(),
					entry.side() == Side.DEBIT ? amount : amount.negate(), BigInteger::add);
		}

		if (netByCurrency.values().stream().anyMatch(net -> net.signum() != 0)) {
			throw new LedgerException(INVALID_REQUEST, "Journal must balance in each currency.");
		}
	}

	/** Creates a linked full reversal with each entry's side swapped */
	public Journal reverse(UUID newId, Instant now, UUID newRequestId) {
		if (type == Type.REVERSAL) {
			throw new LedgerException(STATE_CONFLICT, "A reversal cannot itself be reversed.");
		}

		return new Journal(newId, Type.REVERSAL, now, newRequestId, id,
				entries.stream().map(Entry::opposite).toList());
	}
}
