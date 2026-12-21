package io.github.abdulmalikalayande.beacon.core.poller;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationPriority;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationType;
import io.github.abdulmalikalayande.beacon.api.port.DeliveryHandler;
import io.github.abdulmalikalayande.beacon.api.port.NotificationQueue;
import io.github.abdulmalikalayande.beacon.core.config.BeaconCoreTestConfig;
import io.github.abdulmalikalayande.beacon.core.delivery.DeliveryResult;
import io.github.abdulmalikalayande.beacon.core.expansion.RequestExpander;
import io.github.abdulmalikalayande.beacon.core.queue.BrokerDeliveryHandler;
import io.github.abdulmalikalayande.beacon.core.queue.DatabaseNotificationQueue;
import io.github.abdulmalikalayande.beacon.core.queue.QueueForwarder;
import io.github.abdulmalikalayande.beacon.core.repository.DeliveryTaskRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The way of a task when the host uses a broker, with a real PostgreSQL and a broker made of a list. */
@DataJpaTest
@TestPropertySource(locations = "classpath:application-test.properties")
@Import(BeaconCoreTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("Delivering through a broker")
class BrokerDeliveryTest {

	private static final Duration RETRY_DELAY = Duration.ofSeconds(10);

	@Autowired private Clock startTime;
	@Autowired private JdbcTemplate jdbcTemplate;
	@Autowired private PlatformTransactionManager transactionManager;
	@Autowired private DeliveryTaskRepository tasks;

	private final Clock clock = mock(Clock.class);
	private final Broker broker = new Broker();
	private Instant now;
	private DatabaseNotificationQueue table;

	@BeforeEach
	void setUp() {
		clearQueue();
		moveTo(startTime.instant());
		table = new DatabaseNotificationQueue(clock, tasks, transactionManager);
	}

	@AfterEach
	void clearQueue() {
		jdbcTemplate.update("DELETE FROM notification_queue");
	}

	@Test
	@DisplayName("a due task is sent to the broker unchanged, and its row is removed once the broker has it")
	void dueTask_goesToTheBroker() {
		DeliveryTask task = task(now);
		table.enqueue(task);

		poll();

		assertThat(broker.messages).containsExactly(task);
		assertThat(rows()).isEmpty();
	}

	@Test
	@DisplayName("a scheduled task, or one held by quiet hours, reaches the broker only when it is due")
	void futureTask_waitsInTheDatabase() {
		table.enqueue(task(now.plusSeconds(3600)));

		poll();
		assertThat(broker.messages).isEmpty();

		moveTo(now.plusSeconds(3600));
		poll();
		assertThat(broker.messages).hasSize(1);
	}

	@Test
	@DisplayName("while the broker is down nothing is lost and no attempt is used up, however long it takes")
	void brokerDown_tasksWait() {
		DeliveryTask task = task(now);
		table.enqueue(task);
		broker.down = true;

		for (int i = 0; i < 10; i++) { // twice as often as a task may be attempted
			poll();
			assertThat(rows()).singleElement().satisfies(row -> assertThat(row)
					.containsEntry("status", "QUEUED").containsEntry("claim_id", null).containsEntry("retry_count", 0));
			moveTo(now.plus(RETRY_DELAY));
		}
		broker.down = false;
		poll();

		assertThat(broker.messages).extracting(DeliveryTask::taskId).containsExactly(task.taskId());
		assertThat(rows()).isEmpty();
	}

	@Test
	@DisplayName("a delivery that failed for now waits in the database, and goes through the broker again when its time comes")
	void failedDelivery_goesRoundAgain() {
		Instant later = now.plusSeconds(30);
		Queue<Integer> attempts = new ConcurrentLinkedQueue<>();
		DeliveryHandler handler = new BrokerDeliveryHandler(task -> {
			attempts.add(task.retryCount());
			return task.retryCount() == 0 ? DeliveryResult.failedAttempt(later) : DeliveryResult.finished();
		}, table);
		table.enqueue(task(now));
		poll();

		handler.deliver(broker.messages.remove());
		poll();
		assertThat(broker.messages).isEmpty(); // not yet

		moveTo(later);
		poll();
		handler.deliver(broker.messages.remove());

		assertThat(attempts).containsExactly(0, 1);
		assertThat(rows()).isEmpty();
	}

	@Test
	@DisplayName("a broker so quick that the delivery fails before the row is removed: the next attempt is not lost")
	void quickBroker_doesNotLoseTheNextAttempt() {
		Instant later = now.plusSeconds(30);
		DeliveryHandler handler = new BrokerDeliveryHandler(task -> DeliveryResult.failedAttempt(later), table);
		broker.onMessage = handler::deliver;
		table.enqueue(task(now));

		poll();

		assertThat(rows()).singleElement().satisfies(row -> assertThat(row)
				.containsEntry("status", "QUEUED").containsEntry("retry_count", 1));
	}

	@Test
	@DisplayName("if the worker fails unexpectedly the listener hears of it, so the broker delivers the message again")
	void unexpectedFailure_reachesTheListener() {
		DeliveryHandler handler = new BrokerDeliveryHandler(task -> { throw new IllegalStateException("unexpected"); }, table);

		assertThatThrownBy(() -> handler.deliver(task(now))).isInstanceOf(IllegalStateException.class);
	}

	@Test
	@DisplayName("the database cannot be its own broker, and the pause between offers must be positive")
	void badForwarders_areRejected() {
		assertThatThrownBy(() -> new QueueForwarder(clock, table, RETRY_DELAY)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new QueueForwarder(clock, broker, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
	}

	// ---- helpers ----

	/** One round; stopping waits until the tasks it claimed have been dealt with. */
	private void poll() {
		QueuePoller poller = new QueuePoller(table, mock(RequestExpander.class),
				new QueueForwarder(clock, broker, RETRY_DELAY), PollerSettings.defaults());
		poller.open();
		poller.round();
		poller.stop();
	}

	private void moveTo(Instant instant) {
		now = instant;
		when(clock.instant()).thenReturn(instant);
	}

	private DeliveryTask task(Instant availableAt) {
		return new DeliveryTask(UUID.randomUUID(), UUID.randomUUID(), "key-1", "user-1", NotificationChannel.SMS,
				NotificationType.OTP, NotificationPriority.HIGH, "ciphertext", 0, now, availableAt);
	}

	private List<Map<String, Object>> rows() {
		return jdbcTemplate.queryForList("SELECT * FROM notification_queue");
	}

	private static final class Broker implements NotificationQueue {
		private final Queue<DeliveryTask> messages = new ConcurrentLinkedQueue<>();
		private volatile boolean down;
		private volatile Consumer<DeliveryTask> onMessage = messages::add;

		@Override
		public void enqueue(DeliveryTask task) {
			if (down) {
				throw new IllegalStateException("broker is down");
			}
			onMessage.accept(task);
		}

		@Override
		public void enqueueDead(DeliveryTask task, String reason) {
			throw new UnsupportedOperationException();
		}
	}
}
