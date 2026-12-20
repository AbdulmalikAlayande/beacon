package io.github.abdulmalikalayande.beacon.core.expansion;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;
import io.github.abdulmalikalayande.beacon.api.dto.NotificationPreference;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;
import io.github.abdulmalikalayande.beacon.api.port.NotificationQueue;
import io.github.abdulmalikalayande.beacon.api.spi.UserPreferenceResolver;
import io.github.abdulmalikalayande.beacon.core.config.BeaconCoreTestConfig;
import io.github.abdulmalikalayande.beacon.core.defaults.DefaultNotificationTypeRegistry;
import io.github.abdulmalikalayande.beacon.core.queue.DatabaseNotificationQueue;
import io.github.abdulmalikalayande.beacon.core.repository.DeliveryTaskRepository;
import io.github.abdulmalikalayande.beacon.core.repository.NotificationRequestRepository;
import io.github.abdulmalikalayande.beacon.core.repository.NotificationStatusRepository;
import io.github.abdulmalikalayande.beacon.core.resilience.RetryPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel.EMAIL;
import static io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel.PUSH;
import static io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel.SMS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The expand step against a real PostgreSQL. Its transactions really commit, so the slice's own
 * per-test transaction is switched off and the tables are cleared before and after each test.
 */
@DataJpaTest
@TestPropertySource(locations = "classpath:application-test.properties")
@Import(BeaconCoreTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("RequestExpander: turning saved requests into one task per channel")
class RequestExpanderTest {

	private static final String USER = "user-1";

	@Autowired private Clock clock;
	@Autowired private JdbcTemplate jdbcTemplate;
	@Autowired private PlatformTransactionManager transactionManager;
	@Autowired private NotificationRequestRepository requests;
	@Autowired private NotificationStatusRepository statuses;
	@Autowired private DeliveryTaskRepository tasks;

	private final UserPreferenceResolver resolver = mock(UserPreferenceResolver.class);
	private Instant now;
	private RequestExpander expander;

	@BeforeEach
	void setUp() {
		clearTables();
		now = clock.instant();
		expander = expanderUsing(new DatabaseNotificationQueue(clock, tasks, transactionManager));
		when(resolver.resolve(anyString())).thenReturn(userWith(EMAIL, SMS, PUSH));
	}

	@AfterEach
	void clearTables() {
		for (String table : List.of("notification_request", "notification_queue", "notification_status")) {
			jdbcTemplate.update("DELETE FROM " + table);
		}
	}

	// ---- a request that can be expanded ----

	@Test
	@DisplayName("a ready request becomes one queued task and one status row per channel, and the request is gone")
	void readyRequest_isExpandedPerChannel() {
		UUID id = request("key-1").channels("EMAIL,SMS").save();

		assertThat(expander.expandReady(10)).isEqualTo(1);

		assertThat(column("SELECT channel FROM notification_queue")).containsExactlyInAnyOrder("EMAIL", "SMS");
		assertThat(column("SELECT channel FROM notification_status")).containsExactlyInAnyOrder("EMAIL", "SMS");
		assertThat(count("notification_request")).isZero();
		assertThat(column("SELECT DISTINCT notification_id::text FROM notification_queue")).containsExactly(id.toString());
	}

	@Test
	@DisplayName("the task carries everything the worker needs")
	void task_carriesEveryField() {
		UUID id = request("key-1").type("PAYMENT_RECEIPT").priority("HIGH").channels("EMAIL").context("ciphertext").save();

		expander.expandReady(10);

		Map<String, Object> task = jdbcTemplate.queryForMap("SELECT * FROM notification_queue");
		assertThat(task).containsEntry("notification_id", id).containsEntry("idempotency_key", "key-1")
				.containsEntry("user_id", USER).containsEntry("channel", "EMAIL")
				.containsEntry("type", "PAYMENT_RECEIPT").containsEntry("priority", "HIGH")
				.containsEntry("encrypted_context", "ciphertext").containsEntry("status", "QUEUED")
				.containsEntry("retry_count", 0).containsEntry("available_at", Timestamp.from(now))
				.containsEntry("claim_id", null);
	}

	@Test
	@DisplayName("a request without channels or a priority uses the type's, limited to what the user enabled")
	void missingChannelsAndPriority_comeFromTheType() {
		when(resolver.resolve(USER)).thenReturn(userWith(EMAIL, SMS));
		request("key-1").type("ORDER_CONFIRMATION").priority(null).save();

		expander.expandReady(10);

		assertThat(column("SELECT channel || ' ' || priority FROM notification_queue")).containsExactly("EMAIL MEDIUM");
	}

	@Test
	@DisplayName("a LOW request made in quiet hours is held until they end, measured from when it was made")
	void lowPriority_isHeldFromWhenItWasRequested() {
		Instant requestedAt = Instant.parse("2026-05-30T22:30:00Z"); // 23:30 in Lagos
		when(resolver.resolve(USER)).thenReturn(userWithQuietHours(LocalTime.of(22, 0), LocalTime.of(6, 0)));
		request("key-1").type("PROMO").priority("LOW").requestedAt(requestedAt).save();

		expander.expandReady(10);

		assertThat(jdbcTemplate.queryForObject("SELECT available_at FROM notification_queue", Timestamp.class).toInstant())
				.isEqualTo(Instant.parse("2026-05-31T05:00:00Z")); // 06:00 in Lagos
	}

	@Test
	@DisplayName("a scheduled request is expanded now, and its task waits for the scheduled time")
	void scheduledRequest_taskWaitsForItsTime() {
		Instant scheduledAt = now.plus(Duration.ofDays(2));
		request("key-1").channels("EMAIL").scheduledAt(scheduledAt).save();

		expander.expandReady(10);

		assertThat(jdbcTemplate.queryForObject("SELECT available_at FROM notification_queue", Timestamp.class).toInstant())
				.isEqualTo(scheduledAt);
	}

	@Test
	@DisplayName("a HIGH request made in quiet hours goes out at once")
	void highPriority_ignoresQuietHours() {
		when(resolver.resolve(USER)).thenReturn(userWithQuietHours(LocalTime.of(3, 0), LocalTime.of(6, 0))); // it is 04:00 in Lagos
		request("key-1").channels("EMAIL").priority("HIGH").save();

		expander.expandReady(10);

		assertThat(jdbcTemplate.queryForObject("SELECT available_at FROM notification_queue", Timestamp.class).toInstant())
				.isEqualTo(now);
	}

	@Test
	@DisplayName("every task gets a status row that starts its history")
	void statusRow_startsTheHistory() {
		UUID id = request("key-1").type("SECURITY_ALERT").channels("SMS").save();

		expander.expandReady(10);

		assertThat(jdbcTemplate.queryForMap("SELECT * FROM notification_status")).containsEntry("notification_id", id)
				.containsEntry("idempotency_key", "key-1").containsEntry("user_id", USER).containsEntry("channel", "SMS")
				.containsEntry("type", "SECURITY_ALERT").containsEntry("status", "QUEUED").containsEntry("retry_count", 0)
				.containsEntry("provider", null).containsEntry("failure_reason", null)
				.containsEntry("created_at", Timestamp.from(now));
	}

	// ---- which requests are taken ----

	@Test
	@DisplayName("a request waiting for its next attempt is left alone")
	void requestNotReadyYet_isLeftAlone() {
		request("key-1").availableAt(now.plusSeconds(1)).save();

		assertThat(expander.expandReady(10)).isZero();
		assertThat(count("notification_request")).isEqualTo(1);
	}

	@Test
	@DisplayName("HIGH goes before a MEDIUM and a LOW that have waited longer, and the batch size is respected")
	void highPriorityFirst_andBatchSizeRespected() {
		request("low").priority("LOW").channels("EMAIL").availableAt(now.minusSeconds(300)).save();
		request("medium").priority("MEDIUM").channels("EMAIL").availableAt(now.minusSeconds(200)).save();
		request("high").priority("HIGH").channels("EMAIL").save();

		assertThat(expander.expandReady(1)).isEqualTo(1);

		assertThat(column("SELECT idempotency_key FROM notification_queue")).containsExactly("high");
		assertThat(count("notification_request")).isEqualTo(2);
	}

	// ---- requests that can never be sent ----

	@Test
	@DisplayName("an unknown user: nothing is queued, and the request stays as FAILED with the reason")
	void unknownUser_requestIsKeptAsFailed() {
		when(resolver.resolve(USER)).thenReturn(null);
		request("key-1").save();

		expander.expandReady(10);

		assertRequest("key-1", "FAILED", "UNKNOWN_USER", 0);
		assertThat(count("notification_queue") + count("notification_status")).isZero();
		assertThat(expander.expandReady(10)).as("it is never tried again").isZero();
	}

	@Test
	@DisplayName("no channel is both requested and enabled: the request stays as FAILED with the reason")
	void noChannelOverlap_requestIsKeptAsFailed() {
		when(resolver.resolve(USER)).thenReturn(userWith(PUSH));
		request("key-1").channels("EMAIL").save();

		expander.expandReady(10);

		assertRequest("key-1", "FAILED", "NO_CHANNEL", 0);
		assertThat(count("notification_queue")).isZero();
	}

	@Test
	@DisplayName("a user whose enabled channels are null or empty is treated as having none")
	void userWithoutChannels_requestIsKeptAsFailed() {
		when(resolver.resolve("null-channels")).thenReturn(
				new NotificationPreference("null-channels", null, null, null, null, "Africa/Lagos", null, null));
		when(resolver.resolve("no-channels")).thenReturn(userWith());
		request("key-1").user("null-channels").save();
		request("key-2").user("no-channels").save();

		expander.expandReady(10);

		assertRequest("key-1", "FAILED", "NO_CHANNEL", 0);
		assertRequest("key-2", "FAILED", "NO_CHANNEL", 0);
	}

	@Test
	@DisplayName("no log line contains the user ID, the key or an exception's message, whatever happens to a request")
	void logs_holdNoPersonalData(CapturedOutput output) {
		when(resolver.resolve("unknown@example.com")).thenReturn(null);
		when(resolver.resolve("broken@example.com")).thenThrow(new IllegalStateException("no answer for ada@example.com"));
		UUID expanded = request("secret-1").user("fine@example.com").channels("EMAIL").save();
		UUID unknown = request("secret-2").user("unknown@example.com").save();
		UUID broken = request("secret-3").user("broken@example.com").save();

		expander.expandReady(10);

		assertThat(output.getAll()).contains(expanded.toString(), unknown.toString(), broken.toString())
				.doesNotContain("@example.com").doesNotContain("secret-");
	}

	@Test
	@DisplayName("a key already used on another channel is rejected, so the same notification is not sent twice")
	void reusedKey_isRejectedOnAnyChannel() {
		request("key-1").channels("EMAIL").save();
		expander.expandReady(10);
		request("key-1").channels("SMS").save();

		expander.expandReady(10);

		assertRequest("key-1", "REJECTED", "DUPLICATE_KEY", 0);
		assertThat(column("SELECT channel FROM notification_queue")).containsExactly("EMAIL");
	}

	// ---- failures ----

	@Test
	@DisplayName("a failing user lookup is tried again in 30 seconds, and does not stop the next request")
	void failingLookup_isRetriedLater_andOthersGoOn() {
		when(resolver.resolve("broken")).thenThrow(new IllegalStateException("no answer for ada@example.com"));
		request("fails").user("broken").priority("HIGH").save();
		request("works").priority("LOW").channels("EMAIL").save();

		assertThat(expander.expandReady(10)).isEqualTo(2);

		assertRequest("fails", "PENDING", "IllegalStateException", 1);
		assertThat(jdbcTemplate.queryForObject("SELECT available_at FROM notification_request", Timestamp.class).toInstant())
				.isEqualTo(now.plusSeconds(30));
		assertThat(column("SELECT idempotency_key FROM notification_queue")).containsExactly("works");
	}

	@Test
	@DisplayName("the fifth failure is the last: the request stays as FAILED, and the reason holds no personal data")
	void fifthFailure_isFinal() {
		when(resolver.resolve(USER)).thenThrow(new IllegalStateException("no answer for ada@example.com"));
		request("key-1").save();

		for (int attempt = 1; attempt <= 5; attempt++) {
			assertThat(expander.expandReady(10)).isEqualTo(1);
			jdbcTemplate.update("UPDATE notification_request SET available_at = ?", Timestamp.from(now));
		}

		assertRequest("key-1", "FAILED", "IllegalStateException", 5);
		assertThat(expander.expandReady(10)).isZero();
	}

	@Test
	@DisplayName("if one channel cannot be queued, none is: no half-sent notification is left behind")
	void failureHalfway_leavesNothingBehind() {
		NotificationQueue realQueue = new DatabaseNotificationQueue(clock, tasks, transactionManager);
		AtomicInteger calls = new AtomicInteger();
		NotificationQueue failsOnTheSecondTask = new NotificationQueue() {
			@Override
			public void enqueue(DeliveryTask task) {
				if (calls.incrementAndGet() == 2) {
					throw new IllegalStateException("queue is down");
				}
				realQueue.enqueue(task);
			}

			@Override
			public void enqueueDead(DeliveryTask task, String reason) {
				throw new UnsupportedOperationException();
			}
		};
		request("key-1").channels("EMAIL,SMS,PUSH").save();

		expanderUsing(failsOnTheSecondTask).expandReady(1);

		assertThat(count("notification_queue") + count("notification_status")).isZero();
		assertRequest("key-1", "PENDING", "IllegalStateException", 1);
	}

	@Test
	@DisplayName("a database error during expansion is recorded too, although it ruins that transaction")
	void databaseError_isStillRecorded() {
		NotificationQueue breaksTheTransaction = mock(NotificationQueue.class, invocation -> {
			jdbcTemplate.execute("SELECT * FROM no_such_table");
			return null;
		});
		request("key-1").channels("EMAIL").save();

		expanderUsing(breaksTheTransaction).expandReady(1);

		assertThat(jdbcTemplate.queryForMap("SELECT status, retry_count FROM notification_request"))
				.containsEntry("status", "PENDING").containsEntry("retry_count", 1);
	}

	// ---- several servers ----

	@Test
	@DisplayName("if another server has handled the request since, this server's failure is not announced")
	void failureOfARequestThatMovedOn_isNotAnnounced(CapturedOutput output) {
		request("key-1").save();
		when(resolver.resolve(anyString())).thenThrow(new IllegalStateException("lookup failed"));
		RetryPolicy otherServerIsFaster = new RetryPolicy() {
			@Override
			public boolean allowsAnotherAfter(int attemptsMade) { // asked after the rollback, before the failure is saved
				jdbcTemplate.update("DELETE FROM notification_request");
				return super.allowsAnotherAfter(attemptsMade);
			}
		};

		new RequestExpander(clock, transactionManager, requests, statuses, mock(NotificationQueue.class), resolver,
				new DefaultNotificationTypeRegistry(), otherServerIsFaster).expandReady(1);

		assertThat(output.getAll()).contains("another server").doesNotContain("it will be tried again");
	}

	@Test
	@DisplayName("a request locked by another server is skipped without waiting")
	void lockedRequest_isSkipped() {
		request("locked").priority("HIGH").channels("EMAIL").save();
		request("free").priority("LOW").channels("EMAIL").save();

		new TransactionTemplate(transactionManager).executeWithoutResult(otherServer -> {
			assertThat(requests.lockNextReady(now)).get().extracting("idempotencyKey").isEqualTo("locked");

			assertThat(expander.expandReady(10)).isEqualTo(1);
		});

		assertThat(column("SELECT idempotency_key FROM notification_queue")).containsExactly("free");
	}

	@Test
	@DisplayName("four servers expanding 40 requests at once expand each exactly once")
	void manyServers_expandEachRequestOnce() throws InterruptedException {
		int servers = 4;
		int requestCount = 40;
		for (int i = 0; i < requestCount; i++) {
			request("key-" + i).channels("EMAIL,SMS").save();
		}
		CountDownLatch ready = new CountDownLatch(servers);
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(servers);
		AtomicInteger expanded = new AtomicInteger();
		AtomicInteger errors = new AtomicInteger();

		try (ExecutorService executor = Executors.newFixedThreadPool(servers)) {
			for (int i = 0; i < servers; i++) {
				executor.submit(() -> {
					try {
						ready.countDown();
						start.await();
						expanded.addAndGet(expander.expandReady(requestCount));
					} catch (Exception e) {
						errors.incrementAndGet();
					} finally {
						done.countDown();
					}
				});
			}
			boolean allReady = ready.await(10, TimeUnit.SECONDS);
			start.countDown(); // before the check: a failed one would leave the others waiting forever
			assertThat(allReady).isTrue();
			assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
		}

		assertThat(errors).hasValue(0);
		assertThat(expanded).hasValue(requestCount);
		assertThat(count("notification_queue")).isEqualTo(requestCount * 2);
		assertThat(count("notification_request")).isZero();
	}

	@Test
	@DisplayName("a batch size below 1 is a mistake, not an empty batch")
	void batchSizeBelowOne_isRejected() {
		assertThatThrownBy(() -> expander.expandReady(0)).isInstanceOf(IllegalArgumentException.class);
	}

	// ---- helpers ----

	private RequestExpander expanderUsing(NotificationQueue queue) {
		return new RequestExpander(clock, transactionManager, requests, statuses, queue, resolver,
				new DefaultNotificationTypeRegistry(),
				new RetryPolicy(5, Duration.ofSeconds(30), Duration.ofHours(1), () -> 0.0));
	}

	private static NotificationPreference userWith(NotificationChannel... channels) {
		return new NotificationPreference(USER, "ada@example.com", "+2348012345678", "token", Set.of(channels),
				"Africa/Lagos", null, null);
	}

	private static NotificationPreference userWithQuietHours(LocalTime start, LocalTime end) {
		return new NotificationPreference(USER, "ada@example.com", null, null, Set.of(EMAIL), "Africa/Lagos", start, end);
	}

	private void assertRequest(String key, String status, String reason, int retryCount) {
		assertThat(jdbcTemplate.queryForMap(
				"SELECT status, failure_reason, retry_count FROM notification_request WHERE idempotency_key = ?", key))
				.containsEntry("status", status).containsEntry("failure_reason", reason).containsEntry("retry_count", retryCount);
	}

	private List<String> column(String sql) {
		return jdbcTemplate.queryForList(sql, String.class);
	}

	private int count(String table) {
		Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
		return count == null ? 0 : count;
	}

	private RequestRow request(String key) {
		return new RequestRow(key);
	}

	/** Writes raw rows, so these tests do not depend on the entity they exercise. */
	private final class RequestRow {
		private final UUID id = UUID.randomUUID();
		private final String key;
		private String user = USER;
		private String type = "SECURITY_ALERT";
		private String priority = "HIGH";
		private String channels;
		private String context;
		private Instant scheduledAt;
		private Instant requestedAt = now;
		private Instant availableAt = now;

		private RequestRow(String key) { this.key = key; }

		RequestRow user(String value) { user = value; return this; }
		RequestRow type(String value) { type = value; return this; }
		RequestRow priority(String value) { priority = value; return this; }
		RequestRow channels(String value) { channels = value; return this; }
		RequestRow context(String value) { context = value; return this; }
		RequestRow scheduledAt(Instant value) { scheduledAt = value; return this; }
		RequestRow requestedAt(Instant value) { requestedAt = value; return this; }
		RequestRow availableAt(Instant value) { availableAt = value; return this; }

		UUID save() {
			jdbcTemplate.update("""
					INSERT INTO notification_request (notification_id, idempotency_key, user_id, type, priority,
					    preferred_channels, encrypted_context, scheduled_at, requested_at, status, available_at, updated_at)
					VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?, ?)
					""", id, key, user, type, priority, channels, context,
					scheduledAt == null ? null : Timestamp.from(scheduledAt), Timestamp.from(requestedAt),
					Timestamp.from(availableAt), Timestamp.from(now));
			return id;
		}
	}
}
