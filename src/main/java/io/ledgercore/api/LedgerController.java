package io.ledgercore.api;

import java.net.URI;
import java.time.Instant;
import java.util.UUID;

import io.ledgercore.application.LedgerService;
import io.ledgercore.domain.Currency;
import io.ledgercore.domain.Money;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
final class LedgerController {
	private final LedgerService ledger;

	LedgerController(LedgerService ledger) {
		this.ledger = ledger;
	}

	@PostMapping("/accounts")
	ResponseEntity<LedgerResponses.Wallet> create(@Valid @RequestBody NewWallet body, HttpServletRequest request) {
		RequestContextFilter.caller(request);

		LedgerResponses.Wallet wallet = LedgerResponses.Wallet.from(ledger.createWallet(body.currency()));

		return created("accounts", wallet.id(), wallet);
	}

	@GetMapping("/accounts/{id}")
	LedgerResponses.Wallet account(@PathVariable UUID id, HttpServletRequest request) {
		RequestContextFilter.caller(request);

		return LedgerResponses.Wallet.from(ledger.wallet(id));
	}

	@GetMapping("/accounts/{id}/entries")
	LedgerResponses.HistoryPage entries(@PathVariable UUID id, @RequestParam(required = false) Long before,
			@RequestParam(defaultValue = "25") int limit, HttpServletRequest request) {
		RequestContextFilter.caller(request);

		return LedgerResponses.HistoryPage.from(ledger.history(id, before, limit));
	}

	@PostMapping("/transfers")
	ResponseEntity<LedgerResponses.Transaction> transfer(@Valid @RequestBody Transfer body,
			HttpServletRequest request) {
		return posted(ledger.transfer(
				RequestContextFilter.key(request),
				RequestContextFilter.id(request),
				body.fromAccountId(),
				body.toAccountId(),
				Money.positive(body.currency(), body.amountMinor())));
	}

	@GetMapping("/transactions/{id}")
	LedgerResponses.Transaction journal(@PathVariable UUID id, HttpServletRequest request) {
		RequestContextFilter.caller(request);

		return LedgerResponses.Transaction.from(ledger.journal(id));
	}

	@PostMapping("/transactions/{id}/reversals")
	ResponseEntity<LedgerResponses.Transaction> reverse(@PathVariable UUID id, HttpServletRequest request) {
		return posted(ledger.reverse(RequestContextFilter.key(request), RequestContextFilter.id(request), id));
	}

	@PostMapping("/holds")
	ResponseEntity<LedgerResponses.Reservation> place(@Valid @RequestBody PlaceHold body,
			HttpServletRequest request) {
		LedgerResponses.Reservation hold = LedgerResponses.Reservation.from(ledger.place(
				RequestContextFilter.key(request),
				RequestContextFilter.id(request),
				body.accountId(),
				Money.positive(body.currency(), body.amountMinor()),
				body.expiresAt()));

		return created("holds", hold.id(), hold);
	}

	@GetMapping("/holds/{id}")
	LedgerResponses.Reservation hold(@PathVariable UUID id, HttpServletRequest request) {
		return LedgerResponses.Reservation.from(ledger.hold(id, RequestContextFilter.caller(request).scope()));
	}

	@PostMapping("/holds/{id}/capture")
	LedgerResponses.Reservation capture(@PathVariable UUID id, @Valid @RequestBody Capture body,
			HttpServletRequest request) {
		return LedgerResponses.Reservation.from(ledger.capture(
				RequestContextFilter.key(request),
				RequestContextFilter.id(request),
				id,
				body.toAccountId()));
	}

	@PostMapping("/holds/{id}/release")
	LedgerResponses.Reservation release(@PathVariable UUID id, HttpServletRequest request) {
		return LedgerResponses.Reservation.from(ledger.release(RequestContextFilter.key(request),
				RequestContextFilter.id(request), id));
	}

	static ResponseEntity<LedgerResponses.Transaction> posted(io.ledgercore.domain.Journal journal) {
		return created("transactions", journal.id(), LedgerResponses.Transaction.from(journal));
	}

	private static <T> ResponseEntity<T> created(String collection, UUID id, T body) {
		return ResponseEntity.created(URI.create("/api/v1/" + collection + "/" + id)).body(body);
	}

	record NewWallet(@NotNull Currency currency) { }

	record Transfer(@NotNull UUID fromAccountId, @NotNull UUID toAccountId,
			@NotNull @Positive @Max(Money.MAX_MINOR) Long amountMinor, @NotNull Currency currency) { }

	record PlaceHold(@NotNull UUID accountId, @NotNull @Positive @Max(Money.MAX_MINOR) Long amountMinor,
			@NotNull Currency currency, @NotNull Instant expiresAt) { }

	record Capture(@NotNull UUID toAccountId) { }
}
