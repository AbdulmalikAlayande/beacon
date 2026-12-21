package io.github.abdulmalikalayande.beacon.core.queue;

import io.github.abdulmalikalayande.beacon.api.enums.QueueType;
import io.github.abdulmalikalayande.beacon.api.port.NotificationQueue;

/**
 * Which queue delivers the tasks: the database, or one the host registered. A host's own queue always
 * wins, whatever {@code beacon.queue.type} says.
 *
 * @param queue the queue in use
 */
public record QueueSelection(NotificationQueue queue) {

	/** @throws IllegalStateException if the host asked for a queue that nobody provides */
	public static QueueSelection of(QueueType type, NotificationQueue queue) {
		if (type != QueueType.DATABASE && queue instanceof DatabaseNotificationQueue) {
			throw new IllegalStateException("beacon.queue.type is " + type + ", but Beacon does not include that queue yet. "
					+ "Register your own NotificationQueue bean, or remove the property to use the database.");
		}
		return new QueueSelection(queue);
	}

	/** @return true if due tasks are sent to another queue, false if they are delivered straight from the database */
	public boolean forwardsTasks() {
		return !(queue instanceof DatabaseNotificationQueue);
	}
}
