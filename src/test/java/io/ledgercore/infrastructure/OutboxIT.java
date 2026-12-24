package io.ledgercore.infrastructure;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.ledgercore.api.LedgerCoreApplication;
import io.ledgercore.application.LedgerService;
import io.ledgercore.application.RequestKey;
import io.ledgercore.domain.Journal;
import io.ledgercore.domain.Money;
import io.ledgercore.testing.TestServices;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static io.ledgercore.domain.Currency.USD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;

@SpringBootTest(classes = LedgerCoreApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
class OutboxIT {
	@Autowired
	private LedgerService ledger;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private OutboxPublisher publisher;

	@Autowired
	private OutboxRepository repository;

	@Autowired
	private OutboxSettings settings;

	@Autowired
	private MeterRegistry metrics;

	@DynamicPropertySource
	static void data(DynamicPropertyRegistry registry) {
		TestServices.register(registry, "outbox_it");
	}

	@BeforeEach
	void clearDeliveryRows() {
		jdbc.sql("TRUNCATE audit_events, processed_events, outbox_events").update();
	}

	@Test
	void shouldCommitTransferWhileKafkaIsUnreachableThenDeliverOnRecovery() throws IOException {
		UUID source = wallet();
		UUID target = wallet();

		postFunding(source);
		publisher.publishBatch();
		awaitAudit(eventOf(ledger.history(source, null, 1).entries().getFirst().journalId()));

		Journal transfer;
		UUID event;

		try (var sink = noBroker(); var offline = offlineFactory(sink, 750)) {
			transfer = ledger.transfer(key(), UUID.randomUUID(), source, target, Money.positive(USD, 25));
			event = eventOf(transfer.id());

			new OutboxPublisher(repository, new KafkaTemplate<>(offline), settings, metrics).publishBatch();

			assertThat(jdbc.sql("""
					SELECT count(*) FROM outbox_events
					WHERE event_id = :id AND published_at IS NULL AND failed_at IS NULL
					  AND lease_token IS NULL AND attempts = 1 AND last_error IS NOT NULL
					""").param("id", event).query(Integer.class).single()).isEqualTo(1);
			assertThat(auditCount(event)).isZero();
			assertThat(ledger.wallet(source).posted().minor()).isEqualTo(75);
			assertThat(ledger.wallet(target).posted().minor()).isEqualTo(25);
			assertThat(ledger.journal(transfer.id())).isEqualTo(transfer);
			assertThat(ledger.reconcile()).isEmpty();
		}

		await().atMost(Duration.ofSeconds(12)).untilAsserted(() -> {
			publisher.publishBatch();
			assertThat(published(event)).isTrue();
		});

		awaitAudit(event);
		assertThat(jdbc.sql("SELECT attempts FROM outbox_events WHERE event_id = :id")
				.param("id", event).query(Integer.class).single()).isEqualTo(2);
	}

	@Test
	void shouldReplayAfterBrokerAckAndFailedDatabaseWriteWithoutDuplicatingTheAuditEffect() {
		Journal journal = postFunding(wallet());
		UUID event = eventOf(journal.id());
		double duplicates = duplicateCount();
		jdbc.sql("ALTER TABLE outbox_events ADD CONSTRAINT test_ack_failure CHECK (published_at IS NULL OR event_id <> '"
				+ event + "')").update();

		try {
			assertThatExceptionOfType(DataIntegrityViolationException.class).isThrownBy(publisher::publishBatch);

			awaitAudit(event);
			assertThat(published(event)).isFalse();

			assertThat(jdbc.sql("SELECT lease_token FROM outbox_events WHERE event_id = :id")
					.param("id", event).query(UUID.class).single()).isNotNull();
		} finally {
			jdbc.sql("ALTER TABLE outbox_events DROP CONSTRAINT test_ack_failure").update();
		}

		makeDue(event);
		publisher.publishBatch();
		await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
			assertThat(duplicateCount()).isEqualTo(duplicates + 1);
			assertThat(auditCount(event)).isEqualTo(1);
			assertThat(published(event)).isTrue();
		});
	}

	@Test
	void shouldRetryFailedSendsThenQuarantineTheEventWithoutClaimingItAgain() throws IOException {
		UUID event = eventOf(postFunding(wallet()).id());
		var retryPolicy = new OutboxSettings(settings.topic(), 1, 2, 50);

		try (var sink = noBroker(); var offline = offlineFactory(sink, 500)) {
			OutboxPublisher failed = new OutboxPublisher(repository, new KafkaTemplate<>(offline), retryPolicy, metrics);
			failed.publishBatch();
			await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
				failed.publishBatch();
				assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE event_id = :id AND failed_at IS NOT NULL")
						.param("id", event).query(Integer.class).single()).isEqualTo(1);
			});
		}

		assertThat(repository.claim(8, 60_000)).isEmpty();
		assertThat(auditCount(event)).isZero();
		assertThat(published(event)).isFalse();
	}

	@Test
	void shouldClaimDisjointBatchesAndRejectCompletionWithAStaleLease() throws Exception {
		UUID wallet = wallet();
		for (int count = 0; count < 6; count++) {
			postFunding(wallet);
		}

		List<OutboxRepository.Claim> first;
		List<OutboxRepository.Claim> second;
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			var left = executor.submit(() -> repository.claim(3, 60_000));
			var right = executor.submit(() -> repository.claim(3, 60_000));
			first = left.get(10, TimeUnit.SECONDS);
			second = right.get(10, TimeUnit.SECONDS);
		}

		assertThat(first).hasSize(3);
		assertThat(second).hasSize(3).extracting(OutboxRepository.Claim::eventId)
				.doesNotContainAnyElementsOf(first.stream().map(OutboxRepository.Claim::eventId).toList());

		var old = first.getFirst();
		makeDue(old.eventId());

		var newLease = repository.claim(3, 60_000).getFirst();
		assertThat(newLease.eventId()).isEqualTo(old.eventId());
		assertThat(repository.published(old)).isFalse();
		assertThat(repository.failed(old, "test", 1, true)).isFalse();
		assertThat(repository.published(newLease)).isTrue();
	}

	@Test
	void shouldLeaveInterruptedClaimForAnotherPublisherAfterShutdown() throws Exception {
		UUID event = eventOf(postFunding(wallet()).id());

		try (var sink = noBroker(); var offline = offlineFactory(sink, 10_000)) {
			var blocked = new OutboxPublisher(repository, new KafkaTemplate<>(offline), settings, metrics);
			AtomicReference<Throwable> failure = new AtomicReference<>();
			Thread worker = Thread.ofPlatform().name("test-outbox-worker").unstarted(blocked::publishBatch);
			worker.setUncaughtExceptionHandler((thread, exception) -> failure.set(exception));

			worker.start();

			try {
				await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->

						assertThat(jdbc.sql("""
								SELECT count(*) FROM outbox_events WHERE event_id = :id AND lease_token IS NOT NULL
								""").param("id", event).query(Integer.class).single()).isEqualTo(1));
			} finally {
				worker.interrupt();
				worker.join(Duration.ofSeconds(8));
			}

			assertThat(worker.isAlive()).isFalse();
			assertThat(failure.get()).isNull();
			assertThat(repository.claim(1, 60_000)).isEmpty();
		}

		makeDue(event);
		publisher.publishBatch();

		awaitAudit(event);
		assertThat(published(event)).isTrue();
	}

	private void makeDue(UUID event) {
		jdbc.sql("""
				UPDATE outbox_events SET next_attempt_at = clock_timestamp(), lease_until = clock_timestamp()
				WHERE event_id = :id
				""").param("id", event).update();
	}

	private void awaitAudit(UUID event) {
		await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(auditCount(event)).isEqualTo(1));
	}

	private int auditCount(UUID event) {
		return jdbc.sql("SELECT count(*) FROM audit_events WHERE event_id = :id").param("id", event)
				.query(Integer.class).single();
	}

	private boolean published(UUID event) {
		return jdbc.sql("SELECT published_at IS NOT NULL FROM outbox_events WHERE event_id = :id").param("id", event)
				.query(Boolean.class).single();
	}

	private double duplicateCount() {
		var counter = metrics.find("ledger.audit.duplicates").counter();
		return counter == null ? 0 : counter.count();
	}

	private UUID eventOf(UUID journal) {
		return jdbc.sql("SELECT event_id FROM outbox_events WHERE aggregate_id = :id")
				.param("id", journal).query(UUID.class).single();
	}

	private UUID wallet() {
		return ledger.createWallet(USD).id();
	}

	private Journal postFunding(UUID wallet) {
		return ledger.fund(key(), UUID.randomUUID(), wallet, Money.positive(USD, 100));
	}

	private RequestKey key() {
		return new RequestKey("outbox", UUID.randomUUID().toString());
	}

	private ServerSocket noBroker() throws IOException {
		return new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
	}

	private OfflineProducer offlineFactory(ServerSocket sink, long maxBlockMs) {
		Map<String, Object> config = new HashMap<>();
		config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:" + sink.getLocalPort());
		config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
		config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
		config.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, maxBlockMs);
		config.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 1000);
		config.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 2000);
		config.put(ProducerConfig.ENABLE_METRICS_PUSH_CONFIG, false);
		config.put(ProducerConfig.CLIENT_ID_CONFIG, "ledger-offline-test");

		return new OfflineProducer(config);
	}

	private static final class OfflineProducer extends DefaultKafkaProducerFactory<String, String>
			implements AutoCloseable {
		private OfflineProducer(Map<String, Object> config) {
			super(config);
			setPhysicalCloseTimeout(1);
		}

		@Override
		public void close() {
			destroy();
		}
	}
}
