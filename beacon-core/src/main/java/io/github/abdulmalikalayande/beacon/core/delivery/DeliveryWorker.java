package io.github.abdulmalikalayande.beacon.core.delivery;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;

/**
 * Does the work for one task and says what should happen to it next.
 *
 * <p>It never changes the task's row in the queue. Only whoever took the task out of the queue can
 * tell whether the task is still theirs, so they act on the result.
 *
 * <p>Implementations are called from several threads at once. A whole delivery, including trying a
 * second provider, must finish well within the queue's stuck timeout; otherwise the task is given to
 * another server while it is still being delivered.
 */
@FunctionalInterface
public interface DeliveryWorker {

	/** @return what should happen to the task, never {@code null} */
	DeliveryResult deliver(DeliveryTask task);
}
