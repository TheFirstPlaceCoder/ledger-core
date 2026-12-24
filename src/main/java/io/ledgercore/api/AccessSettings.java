package io.ledgercore.api;

import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("ledger.access")
record AccessSettings(
		@DefaultValue("local-client") @Pattern(regexp = "[A-Za-z0-9._-]{1,58}") String clientScope,
		@DefaultValue("") @Pattern(regexp = "[A-Za-z0-9._~-]{0,256}") String clientToken,
		@DefaultValue("") @Pattern(regexp = "[A-Za-z0-9._~-]{0,256}") String adminToken) {

	AccessSettings {
		if (!clientToken.isEmpty() && clientToken.equals(adminToken)) {
			throw new IllegalArgumentException("Client and admin tokens must be distinct.");
		}
	}
}
