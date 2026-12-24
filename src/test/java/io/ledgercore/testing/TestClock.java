package io.ledgercore.testing;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** Supplies shared controllable wall time to integration test operations */
public final class TestClock extends Clock {
	public static final Instant INITIAL = Instant.parse("2026-01-01T00:00:00Z");

	private final AtomicReference<Instant> time;
	private final ZoneId zone;

	private TestClock(AtomicReference<Instant> time, ZoneId zone) {
		this.time = time;
		this.zone = zone;
	}

	@Override
	public ZoneId getZone() {
		return zone;
	}

	@Override
	public Clock withZone(ZoneId newZone) {
		return new TestClock(time, newZone);
	}

	@Override
	public Instant instant() {
		return time.get();
	}

	/** Moves the clock forward by the supplied duration */
	public void advance(Duration duration) {
		time.updateAndGet(instant -> instant.plus(duration));
	}

	/** Restores the initial test instant */
	public void reset() {
		time.set(INITIAL);
	}

	@TestConfiguration(proxyBeanMethods = false)
	public static class Config {
		@Bean
		@Primary
		TestClock testClock() {
			return new TestClock(new AtomicReference<>(INITIAL), ZoneOffset.UTC);
		}
	}
}
