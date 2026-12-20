package io.github.abdulmalikalayande.beacon.core.delivery;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;

/**
 * Delivers one task. Whatever takes tasks out of a queue calls this, so every queue can share the
 * same delivery code.
 *
 * <p>Implementations are called from several threads at once. A whole delivery, including trying a
 * second provider, must finish well within the queue's stuck timeout; otherwise the task is given to
 * another server while it is still being delivered.
 */
@FunctionalInterface
public interface DeliveryHandler {

	void deliver(DeliveryTask task);
}
