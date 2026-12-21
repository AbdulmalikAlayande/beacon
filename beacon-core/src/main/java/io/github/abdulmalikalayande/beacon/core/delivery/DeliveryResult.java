package io.github.abdulmalikalayande.beacon.core.delivery;

import java.time.Instant;
import java.util.Objects;

/**
 * What should happen to a task after a {@link DeliveryWorker} had it.
 *
 * @param tryAgainAt      when to try again, or {@code null} if the task is finished
 * @param countsAsAttempt whether trying again uses up one of the task's attempts
 */
public record DeliveryResult(Instant tryAgainAt, boolean countsAsAttempt) {

	private static final DeliveryResult FINISHED = new DeliveryResult(null, false);

	/** Nothing more has to be done: it was sent, passed on, or has failed for good. */
	public static DeliveryResult finished() {
		return FINISHED;
	}

	/** This attempt failed; make another one at the given time. */
	public static DeliveryResult failedAttempt(Instant tryAgainAt) {
		return new DeliveryResult(Objects.requireNonNull(tryAgainAt, "tryAgainAt must not be null"), true);
	}

	/** Nothing was attempted, for example because a broker is down; come back at the given time. */
	public static DeliveryResult notAttempted(Instant tryAgainAt) {
		return new DeliveryResult(Objects.requireNonNull(tryAgainAt, "tryAgainAt must not be null"), false);
	}

	public boolean isFinished() {
		return tryAgainAt == null;
	}
}
