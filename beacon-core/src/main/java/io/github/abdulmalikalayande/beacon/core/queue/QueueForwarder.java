package io.github.abdulmalikalayande.beacon.core.queue;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;
import io.github.abdulmalikalayande.beacon.api.port.NotificationQueue;
import io.github.abdulmalikalayande.beacon.core.delivery.DeliveryResult;
import io.github.abdulmalikalayande.beacon.core.delivery.DeliveryWorker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;

/**
 * Passes tasks on to a broker instead of delivering them. The queue poller uses it in place of the
 * real worker when the host has chosen another queue than the database.
 *
 * <p>Tasks wait in the database until they are due, because not every broker can hold a message until
 * later. While the broker does not take them they stay there, and that uses up none of their attempts.
 */
public class QueueForwarder implements DeliveryWorker {

	public static final Duration DEFAULT_RETRY_DELAY = Duration.ofSeconds(10);

	private static final Logger log = LoggerFactory.getLogger(QueueForwarder.class);

	private final Clock clock;
	private final NotificationQueue broker;
	private final Duration retryDelay;

	/** @param retryDelay how long to leave a task that the broker did not take */
	public QueueForwarder(Clock clock, NotificationQueue broker, Duration retryDelay) {
		if (broker instanceof DatabaseNotificationQueue) {
			throw new IllegalArgumentException("Tasks already wait in the database; forwarding them there would go round in circles");
		}
		if (retryDelay == null || retryDelay.isZero() || retryDelay.isNegative()) {
			throw new IllegalArgumentException("retryDelay must be positive");
		}
		this.clock = clock;
		this.broker = broker;
		this.retryDelay = retryDelay;
	}

	@Override
	public DeliveryResult deliver(DeliveryTask task) {
		try {
			broker.enqueue(task);
			return DeliveryResult.finished();
		} catch (RuntimeException e) {
			log.warn("The queue did not take delivery task {} ({}); it will be offered again", task.taskId(), e.getClass().getSimpleName());
			return DeliveryResult.notAttempted(clock.instant().plus(retryDelay));
		}
	}
}
