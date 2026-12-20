package io.github.abdulmalikalayande.beacon.core.poller;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;
import io.github.abdulmalikalayande.beacon.api.dto.NotificationPreference;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;
import io.github.abdulmalikalayande.beacon.api.spi.UserPreferenceResolver;
import io.github.abdulmalikalayande.beacon.core.config.BeaconCoreTestConfig;
import io.github.abdulmalikalayande.beacon.core.defaults.DefaultNotificationTypeRegistry;
import io.github.abdulmalikalayande.beacon.core.delivery.DeliveryResult;
import io.github.abdulmalikalayande.beacon.core.expansion.RequestExpander;
import io.github.abdulmalikalayande.beacon.core.queue.DatabaseNotificationQueue;
import io.github.abdulmalikalayande.beacon.core.repository.DeliveryTaskRepository;
import io.github.abdulmalikalayande.beacon.core.repository.NotificationRequestRepository;
import io.github.abdulmalikalayande.beacon.core.repository.NotificationStatusRepository;
import io.github.abdulmalikalayande.beacon.core.resilience.RetryPolicy;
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

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The poller on its real timer, with a real PostgreSQL. Only the handler and the host's user lookup are fakes. */
@DataJpaTest
@TestPropertySource(locations = "classpath:application-test.properties")
@Import(BeaconCoreTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("QueuePoller on its real timer, with a real PostgreSQL")
class QueuePollerIntegrationTest {

	private static final Duration LONG_ENOUGH = Duration.ofSeconds(60);
	private static final Duration STUCK = Duration.ofMinutes(5);

	@Autowired private Clock clock;
	@Autowired private JdbcTemplate jdbcTemplate;
	@Autowired private PlatformTransactionManager transactionManager;
	@Autowired private NotificationRequestRepository requests;
	@Autowired private NotificationStatusRepository statuses;
	@Autowired private DeliveryTaskRepository tasks;

	private final Queue<DeliveryTask> delivered = new ConcurrentLinkedQueue<>();
	private final List<QueuePoller> pollers = new ArrayList<>();

	@BeforeEach
	void clearTables() {
		for (String table : List.of("notification_request", "notification_queue", "notification_status")) {
			jdbcTemplate.update("DELETE FROM " + table);
		}
	}

	@AfterEach
	void stopPollers() {
		pollers.forEach(QueuePoller::stop);
		clearTables();
	}

	@Test
	@DisplayName("a saved request reaches the handler, once for each channel")
	void savedRequest_reachesTheHandler() {
		startPoller();
		saveRequest("SMS,PUSH");

		await().atMost(LONG_ENOUGH).until(() -> delivered.size() >= 2);

		assertThat(delivered).extracting(DeliveryTask::channel)
				.containsExactlyInAnyOrder(NotificationChannel.SMS, NotificationChannel.PUSH);
	}

	@Test
	@DisplayName("two servers share the work: every task is delivered once")
	void twoPollers_deliverEachTaskOnce() {
		int count = 40;
		for (int i = 0; i < count; i++) {
			saveTask("QUEUED", clock.instant(), null);
		}

		startPoller();
		startPoller();
		await().atMost(LONG_ENOUGH).until(() -> delivered.size() >= count);
		pollers.forEach(QueuePoller::stop);

		assertThat(delivered).extracting(DeliveryTask::taskId).hasSize(count).doesNotHaveDuplicates();
		assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM notification_queue", Integer.class)).isZero();
	}

	@Test
	@DisplayName("a task whose server died is delivered by another one")
	void taskOfADeadServer_isDelivered() {
		UUID id = saveTask("PROCESSING", clock.instant().minus(STUCK), UUID.randomUUID());

		startPoller();
		await().atMost(LONG_ENOUGH).until(() -> !delivered.isEmpty());

		assertThat(delivered).singleElement().satisfies(task -> {
			assertThat(task.taskId()).isEqualTo(id);
			assertThat(task.retryCount()).isEqualTo(1);
		});
	}

	@Test
	@DisplayName("the host's user lookup hangs: tasks that are already queued still go out")
	void hangingUserLookup_queuedTasksStillGoOut() {
		CountDownLatch lookupStarted = new CountDownLatch(1);
		CountDownLatch lookupAnswers = new CountDownLatch(1);
		Supplier<NotificationPreference> hanging = () -> {
			lookupStarted.countDown();
			try {
				lookupAnswers.await(120, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return user();
		};
		saveRequest("SMS");
		startPoller(delivered::add, hanging);
		await().atMost(LONG_ENOUGH).until(() -> lookupStarted.getCount() == 0);

		UUID queued = saveTask(NotificationChannel.EMAIL, "QUEUED", clock.instant(), null);
		try {
			await().atMost(LONG_ENOUGH).until(() -> !delivered.isEmpty());
			assertThat(delivered).extracting(DeliveryTask::taskId).containsExactly(queued);
		} finally {
			lookupAnswers.countDown();
		}
		await().atMost(LONG_ENOUGH).until(() -> delivered.size() == 2); // and the request goes out once the lookup answers
	}

	@Test
	@DisplayName("the SMS provider hangs on more messages than there are threads: email and push still go out")
	void hangingSms_emailAndPushStillGoOut() {
		CountDownLatch smsProviderAnswers = new CountDownLatch(1);
		for (int i = 0; i < 20; i++) {
			saveTask(NotificationChannel.SMS, "QUEUED", clock.instant(), null);
		}
		AtomicInteger hanging = new AtomicInteger();
		startPoller(task -> {
			if (task.channel() == NotificationChannel.SMS) {
				hanging.incrementAndGet();
				try {
					smsProviderAnswers.await(120, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			delivered.add(task);
		});
		await().atMost(LONG_ENOUGH).until(() -> hanging.get() == PollerSettings.DEFAULT_THREADS);

		saveTask(NotificationChannel.EMAIL, "QUEUED", clock.instant(), null);
		saveTask(NotificationChannel.PUSH, "QUEUED", clock.instant(), null);
		try {
			await().atMost(LONG_ENOUGH).until(() -> delivered.size() >= 2);
			assertThat(delivered).extracting(DeliveryTask::channel)
					.containsExactlyInAnyOrder(NotificationChannel.EMAIL, NotificationChannel.PUSH);
		} finally {
			smsProviderAnswers.countDown();
		}
	}

	private void startPoller() {
		startPoller(delivered::add);
	}

	private void startPoller(Consumer<DeliveryTask> handler) {
		startPoller(handler, QueuePollerIntegrationTest::user);
	}

	private static NotificationPreference user() {
		return new NotificationPreference("user-1", null, "+2348012345678", "token",
				Set.of(NotificationChannel.values()), "Africa/Lagos", null, null);
	}

	private void saveRequest(String channels) {
		Timestamp now = Timestamp.from(clock.instant());
		jdbcTemplate.update("""
				INSERT INTO notification_request (notification_id, idempotency_key, user_id, type, priority,
				    preferred_channels, requested_at, status, available_at, updated_at)
				VALUES (?, 'key-1', 'user-1', 'OTP', 'HIGH', ?, ?, 'PENDING', ?, ?)
				""", UUID.randomUUID(), channels, now, now, now);
	}

	private void startPoller(Consumer<DeliveryTask> handler, Supplier<NotificationPreference> userLookup) {
		UserPreferenceResolver resolver = new UserPreferenceResolver() {
			@Override
			public NotificationPreference resolve(String userId) {
				return userLookup.get();
			}

			@Override
			public List<NotificationPreference> resolveAll(List<String> userIds) {
				throw new UnsupportedOperationException();
			}
		};
		DatabaseNotificationQueue queue = new DatabaseNotificationQueue(clock, tasks, transactionManager);
		RequestExpander expander = new RequestExpander(clock, transactionManager, requests, statuses, queue, resolver,
				new DefaultNotificationTypeRegistry(), new RetryPolicy());
		QueuePoller poller = new QueuePoller(queue, expander, task -> {
			handler.accept(task);
			return DeliveryResult.finished();
		}, new PollerSettings(Duration.ofMillis(50),
				Duration.ofMillis(10), 50, Duration.ofSeconds(2), Map.of(), STUCK, Duration.ofSeconds(20)));
		pollers.add(poller);
		poller.start();
	}

	private UUID saveTask(String status, Instant updatedAt, UUID claimId) {
		return saveTask(NotificationChannel.SMS, status, updatedAt, claimId);
	}

	private UUID saveTask(NotificationChannel channel, String status, Instant updatedAt, UUID claimId) {
		UUID id = UUID.randomUUID();
		Timestamp now = Timestamp.from(clock.instant());
		jdbcTemplate.update("""
				INSERT INTO notification_queue (id, notification_id, idempotency_key, user_id, channel, type, priority,
				    status, available_at, created_at, updated_at, claim_id)
				VALUES (?, ?, ?, 'user-1', ?, 'OTP', 'HIGH', ?, ?, ?, ?, ?)
				""", id, UUID.randomUUID(), "key-" + id, channel.name(), status, now, now, Timestamp.from(updatedAt), claimId);
		return id;
	}
}
