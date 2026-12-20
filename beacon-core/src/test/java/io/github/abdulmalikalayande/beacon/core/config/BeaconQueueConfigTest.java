package io.github.abdulmalikalayande.beacon.core.config;

import io.github.abdulmalikalayande.beacon.api.enums.QueueType;
import io.github.abdulmalikalayande.beacon.api.port.NotificationQueue;
import io.github.abdulmalikalayande.beacon.core.queue.DatabaseNotificationQueue;
import io.github.abdulmalikalayande.beacon.core.queue.QueueSelection;
import io.github.abdulmalikalayande.beacon.core.repository.DeliveryTaskRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@DisplayName("beacon.queue.type: the host picks the queue, or brings its own")
class BeaconQueueConfigTest {

	private final NotificationQueue hostsQueue = mock(NotificationQueue.class);
	private final ApplicationContextRunner beacon = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(BeaconCoreConfig.class, BeaconQueueConfig.class))
			.withBean(DeliveryTaskRepository.class, () -> mock(DeliveryTaskRepository.class))
			.withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));

	@Test
	@DisplayName("without any setting, tasks are delivered straight from the database")
	void defaultIsTheDatabase() {
		beacon.run(context -> {
			assertThat(context.getBean(QueueSelection.class).forwardsTasks()).isFalse();
			assertThat(context.getBean(NotificationQueue.class)).isInstanceOf(DatabaseNotificationQueue.class);
		});
		beacon.withPropertyValues("beacon.queue.type=database").run(context -> assertThat(context).hasNotFailed());
	}

	@ParameterizedTest
	@EnumSource(value = QueueType.class, names = "DATABASE", mode = EnumSource.Mode.EXCLUDE)
	@DisplayName("a queue that is not built yet stops the application and says what to do")
	void unbuiltQueue_stopsTheApplication(QueueType type) {
		beacon.withPropertyValues("beacon.queue.type=" + type.name().toLowerCase(Locale.ROOT)).run(context ->
				assertThat(context).getFailure().rootCause()
						.hasMessageContainingAll("beacon.queue.type", type.name(), "NotificationQueue bean"));
	}

	@Test
	@DisplayName("the host's own queue is used, with or without the property, and tasks still wait in the database")
	void hostsOwnQueue_isUsed() {
		ApplicationContextRunner withOwnQueue = beacon.withBean("hostsQueue", NotificationQueue.class, () -> hostsQueue);
		for (String property : new String[]{"unrelated=1", "beacon.queue.type=kafka"}) {
			withOwnQueue.withPropertyValues(property).run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(context.getBean(QueueSelection.class).queue()).isSameAs(hostsQueue);
				assertThat(context.getBean(QueueSelection.class).forwardsTasks()).isTrue();
				assertThat(context.getBean(NotificationQueue.class)).isSameAs(hostsQueue);
				assertThat(context).hasSingleBean(DatabaseNotificationQueue.class);
			});
		}
	}
}
