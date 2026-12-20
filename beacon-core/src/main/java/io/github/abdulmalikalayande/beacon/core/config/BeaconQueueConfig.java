package io.github.abdulmalikalayande.beacon.core.config;

import io.github.abdulmalikalayande.beacon.api.port.NotificationQueue;
import io.github.abdulmalikalayande.beacon.core.queue.DatabaseNotificationQueue;
import io.github.abdulmalikalayande.beacon.core.queue.QueueSelection;
import io.github.abdulmalikalayande.beacon.core.repository.DeliveryTaskRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Fallback;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;

@Configuration
@EnableConfigurationProperties(BeaconQueueProperties.class)
public class BeaconQueueConfig {

	/**
	 * Always there, because tasks wait in the database whichever queue delivers them. As a fallback it
	 * gives way to the host's own queue wherever a {@link NotificationQueue} is asked for.
	 */
	@Bean
	@Fallback
	@ConditionalOnMissingBean(DatabaseNotificationQueue.class)
	public DatabaseNotificationQueue databaseNotificationQueue(Clock clock, DeliveryTaskRepository deliveryTaskRepository,
															   PlatformTransactionManager transactionManager) {
		return new DatabaseNotificationQueue(clock, deliveryTaskRepository, transactionManager);
	}

	/** Stops the application at startup if the host asked for a queue that nobody provides. */
	@Bean
	public QueueSelection queueSelection(BeaconQueueProperties properties, NotificationQueue queue) {
		return QueueSelection.of(properties.type(), queue);
	}
}
