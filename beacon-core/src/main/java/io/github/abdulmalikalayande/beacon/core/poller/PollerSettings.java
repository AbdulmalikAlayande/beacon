package io.github.abdulmalikalayande.beacon.core.poller;

import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;

import java.time.Duration;
import java.util.Map;

/**
 * How the poller behaves.
 *
 * @param idleDelay       the pause between rounds when there is nothing to do, or a round failed
 * @param busyDelay       the pause between rounds while there is work
 * @param expandBatchSize the most requests expanded in one round
 * @param expandBudget    the longest a round waits for requests to be expanded, and no further request is
 *                        expanded after it. A user lookup that takes longer finishes in the background
 * @param deliveryThreads how many tasks of each channel are delivered at the same time; no more than this
 *                        are claimed. A channel that is left out gets {@link #DEFAULT_THREADS}
 * @param stuckTimeout    how long a claimed task may go without a sign of life before it is put back
 * @param shutdownTimeout how long stopping waits for running deliveries
 */
public record PollerSettings(Duration idleDelay, Duration busyDelay, int expandBatchSize, Duration expandBudget,
							 Map<NotificationChannel, Integer> deliveryThreads, Duration stuckTimeout, Duration shutdownTimeout) {

	public static final int DEFAULT_THREADS = 3;

	public PollerSettings {
		requirePositive("idleDelay", idleDelay);
		requirePositive("busyDelay", busyDelay);
		requirePositive("expandBudget", expandBudget);
		requirePositive("stuckTimeout", stuckTimeout);
		requirePositive("shutdownTimeout", shutdownTimeout);
		if (deliveryThreads == null || deliveryThreads.values().stream().anyMatch(threads -> threads == null || threads < 1)) {
			throw new IllegalArgumentException("deliveryThreads must be at least 1 for every channel");
		}
		deliveryThreads = Map.copyOf(deliveryThreads);
		if (expandBatchSize < 1) {
			throw new IllegalArgumentException("expandBatchSize must be at least 1");
		}
	}

	public int threadsFor(NotificationChannel channel) {
		return deliveryThreads.getOrDefault(channel, DEFAULT_THREADS);
	}

	private static void requirePositive(String name, Duration value) {
		if (value == null || value.isZero() || value.isNegative()) {
			throw new IllegalArgumentException(name + " must be positive");
		}
	}

	public static PollerSettings defaults() {
		return new PollerSettings(Duration.ofSeconds(2), Duration.ofMillis(100), 50, Duration.ofSeconds(2), Map.of(),
				Duration.ofMinutes(5), Duration.ofSeconds(20));
	}
}
