package io.ledgercore.testing;

import java.util.stream.Stream;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.DockerImageName;

/** Provides real PostgreSQL and Kafka to host tests and the isolated Compose test runner */
public final class TestServices {
	private static final Services SERVICES = start();

	private TestServices() { }

	/** Configures an isolated Flyway schema and Kafka topic for one test suite */
	public static void register(DynamicPropertyRegistry registry, String suite) {
		registry.add("spring.datasource.url", () -> SERVICES.jdbcUrl()
				+ (SERVICES.jdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + suite);
		registry.add("spring.datasource.username", SERVICES::user);
		registry.add("spring.datasource.password", SERVICES::password);

		registry.add("spring.flyway.default-schema", () -> suite);
		registry.add("spring.kafka.bootstrap-servers", SERVICES::kafka);
		registry.add("ledger.outbox.topic", () -> "ledger.events.v1." + suite);
		registry.add("ledger.audit.group", () -> "ledger-audit." + suite);

		registry.add("ledger.access.client-token", () -> "testing-client");
		registry.add("ledger.access.admin-token", () -> "testing-admin");

		registry.add("ledger.outbox.enabled", () -> false);
		registry.add("ledger.expiry.enabled", () -> false);
		registry.add("logging.structured.format.console", () -> "");
	}

	private static Services start() {
		String external = System.getenv("LEDGER_TEST_JDBC_URL");
		if (external != null) {
			return new Services(external, requiredEnv("LEDGER_TEST_DB_USER"), requiredEnv("LEDGER_TEST_DB_PASSWORD"),
					requiredEnv("LEDGER_TEST_KAFKA"));
		}

		PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17.10");
		KafkaContainer kafka = new KafkaContainer(DockerImageName.parse("apache/kafka:4.1.2"));

		try {
			Startables.deepStart(Stream.of(postgres, kafka)).join();
		} catch (RuntimeException exception) {
			throw new IllegalStateException("Integration tests require a working Docker daemon for Testcontainers.",
					exception);
		}

		return new Services(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(),
				kafka.getBootstrapServers());
	}

	private static String requiredEnv(String name) {
		String value = System.getenv(name);
		if (value == null || value.isBlank()) {
			throw new IllegalStateException("Compose test mode requires " + name);
		}

		return value;
	}

	private record Services(String jdbcUrl, String user, String password, String kafka) { }
}
