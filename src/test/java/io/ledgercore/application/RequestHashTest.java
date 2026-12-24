package io.ledgercore.application;

import java.util.UUID;

import io.ledgercore.domain.Currency;
import io.ledgercore.domain.LedgerException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class RequestHashTest {
	@Test
	void shouldHashCanonicalFieldsWithUnambiguousBoundaries() {
		UUID id = UUID.randomUUID();

		assertThat(RequestHash.of(id, Currency.USD, 200L)).containsExactly(RequestHash.of(id, Currency.USD, 200));
		assertThat(RequestHash.of("12", "3")).isNotEqualTo(RequestHash.of("1", "23"));
		assertThat(RequestHash.of(id, Currency.USD, 200)).isNotEqualTo(RequestHash.of(id, Currency.EUR, 200));
	}

	@Test
	void shouldRejectKeysOutsideTheRequestContract() {
		assertThat(new RequestKey("an-app", "client:1-2.3").scope()).isEqualTo("an-app");
		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> new RequestKey("scope", "bad key"));
		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> new RequestKey("", "valid"));
		assertThatExceptionOfType(LedgerException.class).isThrownBy(() -> new RequestKey("scope", "a".repeat(129)));
	}
}
