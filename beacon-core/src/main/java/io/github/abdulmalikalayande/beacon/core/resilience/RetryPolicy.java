package io.github.abdulmalikalayande.beacon.core.resilience;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * How often to try, and how long to wait in between. The wait doubles after every attempt, up to a
 * maximum, and up to a fifth is added at random, so that everything that failed in one outage does
 * not come back at the same moment.
 */
public class RetryPolicy {

	/** Attempts in total, the first one included. */
	public static final int DEFAULT_MAX_ATTEMPTS = 5;
	public static final Duration DEFAULT_BASE_DELAY = Duration.ofSeconds(30);
	public static final Duration DEFAULT_MAX_DELAY = Duration.ofHours(1);

	private static final double JITTER_SHARE = 0.2;

	private final int maxAttempts;
	private final Duration baseDelay;
	private final Duration maxDelay;
	private final DoubleSupplier jitter;

	public RetryPolicy() {
		this(DEFAULT_MAX_ATTEMPTS, DEFAULT_BASE_DELAY, DEFAULT_MAX_DELAY, () -> ThreadLocalRandom.current().nextDouble());
	}

	/**
	 * @param jitter gives a number from 0 (inclusive) to 1 (exclusive); replaceable so tests are predictable
	 */
	public RetryPolicy(int maxAttempts, Duration baseDelay, Duration maxDelay, DoubleSupplier jitter) {
		if (maxAttempts < 1) {
			throw new IllegalArgumentException("maxAttempts must be at least 1");
		}
		if (baseDelay.isZero() || baseDelay.isNegative() || maxDelay.compareTo(baseDelay) < 0) {
			throw new IllegalArgumentException("delays must be positive, and maxDelay not shorter than baseDelay");
		}
		if (maxDelay.compareTo(Duration.ofMillis(Long.MAX_VALUE)) > 0) {
			throw new IllegalArgumentException("maxDelay is too long");
		}
		this.maxAttempts = maxAttempts;
		this.baseDelay = baseDelay;
		this.maxDelay = maxDelay;
		this.jitter = Objects.requireNonNull(jitter, "jitter must not be null");
	}

	public boolean allowsAnotherAfter(int attemptsMade) {
		return attemptsMade < maxAttempts;
	}

	/** @return how long to wait after this many failed attempts */
	public Duration delayAfter(int attemptsMade) {
		if (attemptsMade < 1) {
			throw new IllegalArgumentException("attemptsMade must be at least 1");
		}
		Duration delay = baseDelay;
		for (int i = 1; i < attemptsMade && delay.compareTo(maxDelay) < 0; i++) {
			delay = delay.multipliedBy(2);
		}
		if (delay.compareTo(maxDelay) >= 0) {
			return maxDelay;
		}
		Duration withJitter = delay.plusMillis((long) (delay.toMillis() * JITTER_SHARE * jitter.getAsDouble()));
		return withJitter.compareTo(maxDelay) < 0 ? withJitter : maxDelay;
	}
}
