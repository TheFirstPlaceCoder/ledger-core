package io.ledgercore.api;

import java.net.URI;
import java.util.Locale;
import java.util.UUID;

import io.ledgercore.domain.LedgerException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

final class Problems {
	private Problems() { }

	static ProblemDetail from(LedgerException.Code code, String message, UUID requestId, URI instance) {
		HttpStatus status = switch (code) {
			case INVALID_REQUEST -> HttpStatus.BAD_REQUEST;
			case NOT_FOUND -> HttpStatus.NOT_FOUND;
			case STATE_CONFLICT, IDEMPOTENCY_CONFLICT -> HttpStatus.CONFLICT;
			case INSUFFICIENT_FUNDS -> HttpStatus.UNPROCESSABLE_ENTITY;
			case UNAUTHORIZED -> HttpStatus.UNAUTHORIZED;
			case FORBIDDEN -> HttpStatus.FORBIDDEN;
			case INTERNAL_ERROR -> HttpStatus.INTERNAL_SERVER_ERROR;
		};

		ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, message);
		problem.setType(URI.create("urn:ledgercore:problem:" + code.name().toLowerCase(Locale.ROOT)));
		problem.setTitle(status.getReasonPhrase());
		problem.setInstance(instance);
		problem.setProperty("code", code);
		problem.setProperty("requestId", requestId);

		return problem;
	}
}
