package io.github.abdulmalikalayande.beacon.core.queue;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;

import java.util.UUID;

/**
 * A task taken from the database queue, with the claim that holds it.
 *
 * <p>The claim ID is not part of {@link DeliveryTask}, because only the database queue has claims.
 *
 * @param claimId the claim this task was taken under; a later claim of the same task has another one
 * @param task    the task to deliver
 */
public record ClaimedTask(UUID claimId, DeliveryTask task) {
}
