package io.ledgercore.api;

import java.util.List;
import java.util.UUID;

import io.ledgercore.application.LedgerService;
import io.ledgercore.application.LedgerStore;
import io.ledgercore.domain.Currency;
import io.ledgercore.domain.Money;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class AdminController {
	private final LedgerService ledger;

	AdminController(LedgerService ledger) {
		this.ledger = ledger;
	}

	@PostMapping("/api/v1/admin/reconciliation")
	Reconciliation reconcile(HttpServletRequest request) {
		RequestContextFilter.caller(request).requireAdmin();

		List<LedgerStore.Mismatch> mismatches = ledger.reconcile();
		return new Reconciliation(mismatches.size(), mismatches);
	}

	record Reconciliation(int mismatchCount, List<LedgerStore.Mismatch> mismatches) { }

	@RestController
	@Profile("demo")
	static final class DemoFunding {
		private final LedgerService ledger;

		DemoFunding(LedgerService ledger) {
			this.ledger = ledger;
		}

		@PostMapping("/api/v1/fundings")
		ResponseEntity<LedgerResponses.Transaction> fund(@Valid @RequestBody Funding body,
				HttpServletRequest request) {
			RequestContextFilter.caller(request).requireAdmin();

			return LedgerController.posted(ledger.fund(RequestContextFilter.key(request), RequestContextFilter.id(request),
					body.accountId(), Money.positive(body.currency(), body.amountMinor())));
		}

		record Funding(@NotNull UUID accountId, @NotNull @Positive @Max(Money.MAX_MINOR) Long amountMinor,
				@NotNull Currency currency) { }
	}
}
