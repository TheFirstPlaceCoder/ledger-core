package io.ledgercore.application;

import java.util.regex.Pattern;

import io.ledgercore.domain.LedgerException;

import static io.ledgercore.domain.LedgerException.Code.INVALID_REQUEST;

/**
 * A caller-scoped key for one idempotent operation
 *
 * @param scope the authenticated caller's stable scope
 * @param value the opaque client-generated key
 */
public record RequestKey(String scope, String value) {
	private static final Pattern SCOPE = Pattern.compile("[A-Za-z0-9._-]{1,64}");
	private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

	/** Validates the caller scope and portable idempotency key format */
	public RequestKey {
		if (scope == null || !SCOPE.matcher(scope).matches() || value == null || !KEY.matcher(value).matches()) {
			throw new LedgerException(INVALID_REQUEST, "Invalid Idempotency-Key.");
		}
	}
}
