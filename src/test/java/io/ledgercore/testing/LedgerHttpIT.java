package io.ledgercore.testing;

import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import io.ledgercore.api.LedgerCoreApplication;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = {LedgerCoreApplication.class, TestClock.Config.class},
		webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "ledger.audit.enabled=false")
@ActiveProfiles("demo")
class LedgerHttpIT {
	private static final String CLIENT = "testing-client";
	private static final String ADMIN = "testing-admin";
	private static final String BASE = "/api/v1";

	@Autowired
	private TestRestTemplate http;

	@DynamicPropertySource
	static void data(DynamicPropertyRegistry registry) {
		TestServices.register(registry, "http_it");
	}

	@Test
	void shouldRepeatTransferAndCaptureWithoutMovingMoneyTwice() {
		String first = wallet("USD");
		String second = wallet("USD");
		fund(first);

		String key = randomKey();
		var post = request(HttpMethod.POST, "/transfers", CLIENT, key, transfer(first, second, 2500));
		assertThat(post.getStatusCode()).isEqualTo(HttpStatus.CREATED);
		String id = post.getBody().get("id").asText();
		assertThat(post.getHeaders().getLocation()).hasToString(BASE + "/transactions/" + id);

		var reordered = request(HttpMethod.POST, "/transfers", CLIENT, key,
				"""
				{"amountMinor":2500,"currency":"USD","toAccountId":"%s","fromAccountId":"%s"}
				""".formatted(second, first));
		assertThat(reordered.getBody()).isEqualTo(post.getBody());

		assertProblem(request(HttpMethod.POST, "/transfers", CLIENT, key, transfer(first, second, 2501)),
				HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
		assertThat(request(HttpMethod.GET, "/transactions/" + id, CLIENT, null, null).getBody()).isEqualTo(post.getBody());
		balance(first, 7500, 0, 7500);
		balance(second, 2500, 0, 2500);

		var hold = request(HttpMethod.POST, "/holds", CLIENT, randomKey(), Map.of("accountId", first,
				"amountMinor", 1000, "currency", "USD", "expiresAt", TestClock.INITIAL.plusSeconds(60).toString()));
		assertThat(hold.getStatusCode()).isEqualTo(HttpStatus.CREATED);
		String holdId = hold.getBody().get("id").asText();
		assertProblem(request(HttpMethod.GET, "/holds/" + holdId, ADMIN, null, null), HttpStatus.NOT_FOUND, "NOT_FOUND");
		balance(first, 7500, 1000, 6500);

		String captureKey = randomKey();
		var capture = request(HttpMethod.POST, "/holds/" + holdId + "/capture", CLIENT, captureKey,
				Map.of("toAccountId", second));
		assertThat(capture.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertThat(capture.getBody().get("status").asText()).isEqualTo("CAPTURED");
		assertThat(request(HttpMethod.POST, "/holds/" + holdId + "/capture", CLIENT, captureKey,
				Map.of("toAccountId", second)).getBody()).isEqualTo(capture.getBody());
		balance(first, 6500, 0, 6500);
		balance(second, 3500, 0, 3500);

		assertProblem(request(HttpMethod.POST, "/transfers", CLIENT, randomKey(), transfer(first, second, 6501)),
				HttpStatus.UNPROCESSABLE_ENTITY, "INSUFFICIENT_FUNDS");

		String eur = wallet("EUR");
		assertProblem(request(HttpMethod.POST, "/transfers", CLIENT, randomKey(), transfer(first, eur, 1)),
				HttpStatus.BAD_REQUEST, "INVALID_REQUEST");

		var reconciliation = request(HttpMethod.POST, "/admin/reconciliation", ADMIN, null, null);
		assertThat(reconciliation.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertThat(reconciliation.getBody().get("mismatchCount").asInt()).isZero();
	}

	@Test
	void shouldRequireCredentialsAndRejectIncompleteOrCoercedRequests() {
		var unauthenticated = request(HttpMethod.POST, "/accounts", null, null, Map.of("currency", "USD"));
		assertProblem(unauthenticated, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
		assertThat(unauthenticated.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");

		assertProblem(request(HttpMethod.POST, "/admin/reconciliation", CLIENT, null, null),
				HttpStatus.FORBIDDEN, "FORBIDDEN");
		assertProblem(request(HttpMethod.POST, "/fundings", CLIENT, randomKey(),
				Map.of("accountId", UUID.randomUUID(), "currency", "USD", "amountMinor", 1)),
				HttpStatus.FORBIDDEN, "FORBIDDEN");

		assertProblem(request(HttpMethod.POST, "/accounts", CLIENT, null, Map.of("currency", 0)),
				HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
		assertProblem(request(HttpMethod.POST, "/accounts", CLIENT, null, Map.of("currency", "GBP")),
				HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
		assertProblem(request(HttpMethod.GET, "/accounts/not-a-uuid", CLIENT, null, null),
				HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
		assertProblem(request(HttpMethod.GET, "/accounts/" + UUID.randomUUID(), CLIENT, null, null),
				HttpStatus.NOT_FOUND, "NOT_FOUND");

		String from = wallet("USD");
		String to = wallet("USD");
		assertProblem(request(HttpMethod.POST, "/transfers", CLIENT, null, transfer(from, to, 1)),
				HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
		for (Object invalid : new Object[]{"500", 1.0, 0, -1, Long.MAX_VALUE}) {
			assertProblem(request(HttpMethod.POST, "/transfers", CLIENT, randomKey(), transfer(from, to, invalid)),
					HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
		}
		assertProblem(request(HttpMethod.POST, "/transfers", CLIENT, randomKey(), transfer(from, from, 1)),
				HttpStatus.BAD_REQUEST, "INVALID_REQUEST");

		assertThat(http.getForEntity("/actuator/health/readiness", JsonNode.class).getBody().get("status").asText())
				.isEqualTo("UP");
	}

	@Test
	void shouldReturnStableDescendingHistoryAndLinkedReversals() {
		String source = wallet("USD");
		String target = wallet("USD");
		fund(source);

		String first = request(HttpMethod.POST, "/transfers", CLIENT, randomKey(),
				transfer(source, target, 25)).getBody().get("id").asText();
		String second = request(HttpMethod.POST, "/transfers", CLIENT, randomKey(),
				transfer(source, target, 25)).getBody().get("id").asText();

		String history = "/accounts/" + source + "/entries";
		var page = request(HttpMethod.GET, history + "?limit=1", CLIENT, null, null).getBody();
		assertThat(page.get("entries").get(0).get("journalId").asText()).isEqualTo(second);

		var reversal = request(HttpMethod.POST, "/transactions/" + second + "/reversals", CLIENT, randomKey(), null);
		assertThat(reversal.getStatusCode()).isEqualTo(HttpStatus.CREATED);
		assertThat(reversal.getBody().get("reverses").asText()).isEqualTo(second);

		var next = request(HttpMethod.GET, history + "?limit=1&before=" + page.get("nextBefore").asLong(),
				CLIENT, null, null).getBody();
		assertThat(next.get("entries").get(0).get("journalId").asText()).isEqualTo(first);
		assertProblem(request(HttpMethod.POST, "/transactions/" + second + "/reversals", CLIENT, randomKey(), null),
				HttpStatus.CONFLICT, "STATE_CONFLICT");
		balance(source, 9975, 0, 9975);
	}

	private String wallet(String currency) {
		var response = request(HttpMethod.POST, "/accounts", CLIENT, null, Map.of("currency", currency));
		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);

		return response.getBody().get("id").asText();
	}

	private void fund(String id) {
		assertThat(request(HttpMethod.POST, "/fundings", ADMIN, randomKey(),
				Map.of("accountId", id, "currency", "USD", "amountMinor", 10000)).getStatusCode())
				.isEqualTo(HttpStatus.CREATED);
	}

	private void balance(String id, long posted, long held, long available) {
		var response = request(HttpMethod.GET, "/accounts/" + id, CLIENT, null, null);
		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertThat(response.getBody().get("postedMinor").asLong()).isEqualTo(posted);
		assertThat(response.getBody().get("heldMinor").asLong()).isEqualTo(held);
		assertThat(response.getBody().get("availableMinor").asLong()).isEqualTo(available);
	}

	private ResponseEntity<JsonNode> request(HttpMethod method, String path, String token, String key, Object body) {
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.APPLICATION_JSON);

		if (token != null) {
			headers.setBearerAuth(token);
		}
		if (key != null) {
			headers.set("Idempotency-Key", key);
		}

		return http.exchange(BASE + path, method, new HttpEntity<>(body, headers), JsonNode.class);
	}

	private static void assertProblem(ResponseEntity<JsonNode> response, HttpStatus status, String code) {
		assertThat(response.getStatusCode()).isEqualTo(status);
		assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
		assertThat(response.getBody().get("code").asText()).isEqualTo(code);
		assertThat(response.getBody().get("requestId").asText()).isEqualTo(response.getHeaders().getFirst("X-Request-Id"));
		assertThat(response.getBody().has("trace")).isFalse();
	}

	private static Map<String, Object> transfer(String source, String destination, Object amount) {
		return Map.of("fromAccountId", source, "toAccountId", destination, "currency", "USD", "amountMinor", amount);
	}

	private static String randomKey() {
		return UUID.randomUUID().toString();
	}
}
