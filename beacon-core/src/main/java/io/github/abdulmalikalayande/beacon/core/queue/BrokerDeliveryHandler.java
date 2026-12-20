package io.github.abdulmalikalayande.beacon.core.queue;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;
import io.github.abdulmalikalayande.beacon.api.port.DeliveryHandler;
import io.github.abdulmalikalayande.beacon.core.delivery.DeliveryResult;
import io.github.abdulmalikalayande.beacon.core.delivery.DeliveryWorker;

/**
 * Takes tasks that come back from a broker and gives them to the worker. A task that must be tried
 * again goes back to the database, which sends it to the broker once more when its time has come.
 */
public class BrokerDeliveryHandler implements DeliveryHandler {

	private final DeliveryWorker worker;
	private final DatabaseNotificationQueue waitingTasks;

	public BrokerDeliveryHandler(DeliveryWorker worker, DatabaseNotificationQueue waitingTasks) {
		this.worker = worker;
		this.waitingTasks = waitingTasks;
	}

	@Override
	public void deliver(DeliveryTask task) {
		DeliveryResult result = worker.deliver(task);
		if (!result.isFinished()) {
			waitingTasks.enqueueAgain(task, result.tryAgainAt(), result.countsAsAttempt());
		}
	}
}
