package io.github.abdulmalikalayande.beacon.core.poller;

import java.time.Duration;

/**
 * How the poller behaves.
 *
 * @param idleDelay       the pause between rounds when there is nothing to do, or a round failed
 * @param busyDelay       the pause between rounds while there is work
 * @param expandBatchSize the most requests expanded in one round
 * @param expandBudget    no further request is expanded once a round has spent this long on it, so slow
 *                        user lookups cannot hold up deliveries for long
 * @param deliveryThreads how many tasks are delivered at the same time; no more than this are claimed
 * @param stuckTimeout    how long a claimed task may go without a sign of life before it is put back
 * @param shutdownTimeout how long stopping waits for running deliveries
 */
public record PollerSettings(Duration idleDelay, Duration busyDelay, int expandBatchSize, Duration expandBudget,
							 int deliveryThreads, Duration stuckTimeout, Duration shutdownTimeout) {

	public PollerSettings {
		requirePositive("idleDelay", idleDelay);
		requirePositive("busyDelay", busyDelay);
		requirePositive("expandBudget", expandBudget);
		requirePositive("stuckTimeout", stuckTimeout);
		requirePositive("shutdownTimeout", shutdownTimeout);
		if (expandBatchSize < 1) {
			throw new IllegalArgumentException("expandBatchSize must be at least 1");
		}
		if (deliveryThreads < 1) {
			throw new IllegalArgumentException("deliveryThreads must be at least 1");
		}
	}

	private static void requirePositive(String name, Duration value) {
		if (value == null || value.isZero() || value.isNegative()) {
			throw new IllegalArgumentException(name + " must be positive");
		}
	}

	public static PollerSettings defaults() {
		return new PollerSettings(Duration.ofSeconds(2), Duration.ofMillis(100), 50, Duration.ofSeconds(2), 5,
				Duration.ofMinutes(5), Duration.ofSeconds(20));
	}
}
