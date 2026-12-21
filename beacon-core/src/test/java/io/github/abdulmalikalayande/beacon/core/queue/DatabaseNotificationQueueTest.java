package io.github.abdulmalikalayande.beacon.core.queue;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationPriority;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationStatus;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationType;
import io.github.abdulmalikalayande.beacon.core.config.BeaconCoreTestConfig;
import io.github.abdulmalikalayande.beacon.core.config.BeaconQueueConfig;
import io.github.abdulmalikalayande.beacon.core.util.TestEncryptionUtil;
import jakarta.validation.ConstraintViolationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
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
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@Import({ValidationAutoConfiguration.class, BeaconCoreTestConfig.class, BeaconQueueConfig.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(locations = "classpath:application-test.properties")
class DatabaseNotificationQueueTest {
	
	private static final Duration TIMEOUT = Duration.ofMinutes(5);
	
	@Autowired
	Clock clock;
	@Autowired
	DatabaseNotificationQueue queue;
	@Autowired
	private PlatformTransactionManager transactionManager;
	@Autowired
	private JdbcTemplate jdbcTemplate;
	
	@BeforeEach
	void setUp() {
		clearQueue();
	}
	
	@AfterEach
	void tearDown() {
		clearQueue();
	}
	
	/** These tests really commit, so rows would otherwise leak into other tests. */
	private void clearQueue() {
		jdbcTemplate.update("DELETE FROM notification_queue");
	}
	
	/**
	 * Creates a test delivery task with encrypted context.
	 *
	 * @return a populated delivery task ready for database testing
	 */
	private DeliveryTask deliveryTask(String context, NotificationChannel channel){
		String encryptedContext = TestEncryptionUtil.encrypt(context);
		return new DeliveryTask(
			UUID.randomUUID(),
			UUID.randomUUID(),
			"test-idempotency-key",
			UUID.randomUUID().toString(),
			channel,
			NotificationType.OTP,
			NotificationPriority.HIGH,
			encryptedContext,
			3,
			clock.instant(),
			clock.instant().plus(10, ChronoUnit.MINUTES)
		);
	}
	
	private void assertRowMatchesTask(DeliveryTask task) {
		Map<String, Object> row = jdbcTemplate.queryForMap(
			"SELECT * FROM notification_queue WHERE id = ?",
			task.taskId()
		);
		
		assertAll("row for task " + task.taskId(),
			() -> assertEquals(task.taskId().toString(), row.get("id").toString()),
			() -> assertEquals(task.notificationId().toString(), row.get("notification_id").toString()),
			() -> assertEquals(task.idempotencyKey(), row.get("idempotency_key")),
			() -> assertEquals(task.userId(), row.get("user_id")),
			() -> assertEquals(task.channel().name(), row.get("channel")),
			() -> assertEquals(task.type().name(), row.get("type")),
			() -> assertEquals(task.priority().name(), row.get("priority")),
			() -> assertEquals(task.encryptedContext(), row.get("encrypted_context")),
			() -> assertEquals("QUEUED", row.get("status")),
			() -> assertEquals(task.retryCount(), row.get("retry_count")),
			() -> assertEquals(task.availableAt(), ((Timestamp) row.get("available_at")).toInstant()),
			() -> assertEquals(task.createdAt(), ((Timestamp) row.get("created_at")).toInstant()),
			() -> assertEquals(clock.instant(), ((Timestamp) row.get("updated_at")).toInstant())
		);
	}
	
	
	@Test
	@DisplayName("putting in one task saves one row with every field intact")
	void putIn_oneTask_savesOneRowWithAllFields() {
		String contextJson = "{\"message\":\"Hello, World!\", \"otp\":\"547320\"}";
		DeliveryTask deliveryTask = deliveryTask(contextJson, NotificationChannel.EMAIL);
		queue.enqueue(deliveryTask);
		
		assertRowMatchesTask(deliveryTask);
	}
	
	@Test
	@DisplayName("putting in several tasks saves all of them")
	void putIn_severalTasks_savesAll() {
		List<DeliveryTask> deliveryTasks = List.of(
			deliveryTask("{\"message\":\"Hello, World!\", \"otp\":\"547320\"}", NotificationChannel.SMS),
			deliveryTask("{\"message\":\"Hello, World!\", \"otp\":\"547320\"}", NotificationChannel.EMAIL),
			deliveryTask("{\"message\":\"Hello, World!\", \"otp\":\"547320\"}", NotificationChannel.PUSH)
		);
		deliveryTasks.forEach(queue::enqueue);
		Integer rowCount = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM notification_queue", Integer.class);
		assertEquals(deliveryTasks.size(), rowCount, "exactly one row per task, no more, no less");
		deliveryTasks.forEach(this::assertRowMatchesTask);
	}
	
	@Test
	@DisplayName("putting in null is rejected with a clear error")
	void putIn_null_rejectedClearly() {
		assertThrows(ConstraintViolationException.class, () -> queue.enqueue(null), "must not be null");
	}
	
	// ================================================================
	// 2. CLAIMING: PICKING THE RIGHT ROWS
	// ================================================================
	
	@Test
	@DisplayName("claims a QUEUED row whose available_at is in the past")
	void claim_queuedRowInThePast_isClaimed() {
		UUID id = row().availableAt(now().minusSeconds(60)).save();
		
		assertThat(claimedIds(10)).containsExactly(id);
	}
	
	@Test
	@DisplayName("claims a row whose available_at is exactly now")
	void claim_rowAvailableExactlyNow_isClaimed() {
		UUID id = row().availableAt(now()).save();
		
		assertThat(claimedIds(10)).containsExactly(id);
	}
	
	@Test
	@DisplayName("does not claim a row whose available_at is in the future")
	void claim_rowInTheFuture_isNotClaimed() {
		// The fixed test clock is behind the real date, so this also proves that "now" comes
		// from the Clock: a query using the database's now() would claim the row.
		row().availableAt(now().plusSeconds(1)).save();
		
		assertThat(queue.claim(NotificationChannel.EMAIL, 10)).isEmpty();
	}
	
	@Test
	@DisplayName("only QUEUED rows are claimed, whatever other status a row has")
	void claim_onlyQueuedStatusIsClaimed() {
		for (NotificationStatus status : NotificationStatus.values()) {
			if (status != NotificationStatus.QUEUED) {
				row().status(status).save();
			}
		}
		UUID queued = row().save();
		
		assertThat(claimedIds(50)).containsExactly(queued);
	}
	
	@Test
	@DisplayName("claiming an empty queue returns an empty result, not an error")
	void claim_emptyQueue_returnsEmpty() {
		assertThat(queue.claim(NotificationChannel.EMAIL, 10)).isEmpty();
	}
	
	@Test
	@DisplayName("never returns more rows than the batch size, and leaves the rest in the queue")
	void claim_respectsBatchSize() {
		saveRows(10);
		
		assertThat(queue.claim(NotificationChannel.EMAIL, 3)).hasSize(3);
		assertThat(countWithStatus("PROCESSING")).isEqualTo(3);
		assertThat(countWithStatus("QUEUED")).isEqualTo(7);
	}
	
	@Test
	@DisplayName("returns everything ready when fewer rows exist than the batch size")
	void claim_fewerRowsThanBatch_returnsAllReady() {
		saveRows(2);
		
		assertThat(queue.claim(NotificationChannel.EMAIL, 10)).hasSize(2);
	}
	
	@Test
	@DisplayName("a batch size of zero or less is rejected")
	void claim_invalidBatchSize_rejected() {
		assertThrows(IllegalArgumentException.class, () -> queue.claim(NotificationChannel.EMAIL, 0));
		assertThrows(IllegalArgumentException.class, () -> queue.claim(NotificationChannel.EMAIL, -1));
	}
	
	@Test
	@DisplayName("among equal priorities, the oldest ready rows are claimed first")
	void claim_oldestAvailableFirst() {
		UUID newest = row().availableAt(now().minusSeconds(10)).save();
		UUID oldest = row().availableAt(now().minusSeconds(30)).save();
		UUID middle = row().availableAt(now().minusSeconds(20)).save();
		
		assertThat(claimedIds(2)).containsExactly(oldest, middle);
		assertThat(claimedIds(2)).containsExactly(newest);
	}
	
	@Test
	@DisplayName("HIGH is claimed before MEDIUM and LOW rows that have waited longer")
	void claim_higherPriorityFirst_evenIfNewer() {
		UUID low = row().priority(NotificationPriority.LOW).availableAt(now().minusSeconds(300)).save();
		UUID medium = row().priority(NotificationPriority.MEDIUM).availableAt(now().minusSeconds(200)).save();
		UUID high = row().priority(NotificationPriority.HIGH).availableAt(now()).save();
		
		assertThat(claimedIds(10)).containsExactly(high, medium, low);
	}
	
	@Test
	@DisplayName("only tasks of the asked channel are claimed, however urgent the others are")
	void claim_onlyTheAskedChannel() {
		UUID email = row().priority(NotificationPriority.LOW).save();
		UUID sms = row().channel(NotificationChannel.SMS).priority(NotificationPriority.HIGH).save();
		
		assertThat(claimedIds(10)).containsExactly(email);
		assertThat(stored(sms)).containsEntry("status", "QUEUED").containsEntry("claim_id", null);
		assertThat(queue.claim(NotificationChannel.PUSH, 10)).isEmpty();
		assertThat(queue.claim(NotificationChannel.SMS, 10)).hasSize(1);
	}
	
	// ================================================================
	// 3. CLAIMING: WHAT HAPPENS TO CLAIMED ROWS
	// ================================================================
	
	@Test
	@DisplayName("claimed rows are PROCESSING in the database, under the claim ID that was returned")
	void claim_marksRowsProcessing() {
		UUID id = row().save();
		
		ClaimedTask claimed = queue.claim(NotificationChannel.EMAIL, 1).getFirst();
		
		assertThat(claimed.claimId()).isNotNull();
		assertThat(stored(id)).containsEntry("status", "PROCESSING").containsEntry("claim_id", claimed.claimId());
	}
	
	@Test
	@DisplayName("claimed rows have updated_at set to the Clock's time")
	void claim_setsUpdatedAtFromClock() {
		UUID id = row().updatedAt(now().minusSeconds(3600)).save();
		
		queue.claim(NotificationChannel.EMAIL, 1);
		
		assertThat(stored(id)).containsEntry("updated_at", Timestamp.from(now()));
	}
	
	@Test
	@DisplayName("a row claimed once is not returned by the next claim")
	void claim_sameRowNeverReturnedTwice() {
		row().save();
		
		assertThat(queue.claim(NotificationChannel.EMAIL, 10)).hasSize(1);
		assertThat(queue.claim(NotificationChannel.EMAIL, 10)).isEmpty();
	}
	
	@Test
	@DisplayName("the claimed task carries every field the worker will need")
	void claim_returnedTaskHasAllFields() {
		// The clock's time has no more than microseconds, so the stored times come back unchanged.
		DeliveryTask original = new DeliveryTask(UUID.randomUUID(), UUID.randomUUID(), "key-1", "user-1",
				NotificationChannel.PUSH, NotificationType.PAYMENT_FAILED, NotificationPriority.LOW, "ciphertext", 2,
				now().minusSeconds(90), now().minusSeconds(30));
		queue.enqueue(original);
		
		assertThat(queue.claim(NotificationChannel.PUSH, 1).getFirst().task()).isEqualTo(original);
	}
	
	@Test
	@DisplayName("claiming does not change retry_count, available_at, or created_at")
	void claim_doesNotChangeOtherFields() {
		UUID id = row().retryCount(2).availableAt(now().minusSeconds(30)).save();
		Map<String, Object> before = stored(id);
		
		assertThat(queue.claim(NotificationChannel.EMAIL, 1)).hasSize(1);
		
		assertThat(stored(id)).containsEntry("retry_count", before.get("retry_count"))
				.containsEntry("available_at", before.get("available_at"))
				.containsEntry("created_at", before.get("created_at"));
	}
	
	@Test
	@DisplayName("a claim is committed at once: a surrounding transaction that rolls back does not undo it")
	void claim_isItsOwnTransaction() {
		UUID id = row().save();
		
		new TransactionTemplate(transactionManager).executeWithoutResult(surrounding -> {
			queue.claim(NotificationChannel.EMAIL, 1);
			surrounding.setRollbackOnly();
		});
		
		assertThat(stored(id)).containsEntry("status", "PROCESSING");
	}
	
	// ================================================================
	// WHAT HAPPENS TO A TASK AFTER IT WAS WORKED ON
	// ================================================================

	@Test
	@DisplayName("a finished task is removed, and only that one")
	void finish_removesTheRow() {
		UUID id = row().availableAt(now().minusSeconds(10)).save();
		UUID other = row().save();
		ClaimedTask claimed = queue.claim(NotificationChannel.EMAIL, 2).getFirst();
		assertThat(claimed.task().taskId()).isEqualTo(id);

		assertThat(queue.finish(claimed)).isTrue();

		assertThat(jdbcTemplate.queryForList("SELECT id FROM notification_queue", UUID.class)).containsExactly(other);
	}

	@Test
	@DisplayName("a task put back waits for its time, without a claim, and the attempt is counted only if there was one")
	void putBack_waitsAgain() {
		Instant later = now().plusSeconds(90);
		for (boolean counts : List.of(true, false)) {
			UUID id = row().retryCount(2).save();
			ClaimedTask claimed = queue.claim(NotificationChannel.EMAIL, 1).getFirst();

			assertThat(queue.putBack(claimed, later, counts)).isTrue();

			assertThat(stored(id)).containsEntry("status", "QUEUED").containsEntry("claim_id", null)
					.containsEntry("retry_count", counts ? 3 : 2).containsEntry("available_at", Timestamp.from(later));
			assertThat(queue.claim(NotificationChannel.EMAIL, 1)).isEmpty();
		}
	}

	@Test
	@DisplayName("a server that lost its claim can neither remove the task nor put it back")
	void lostClaim_cannotTouchTheTask() {
		UUID id = row().save();
		ClaimedTask lost = queue.claim(NotificationChannel.EMAIL, 1).getFirst();
		jdbcTemplate.update("UPDATE notification_queue SET updated_at = ?", Timestamp.from(now().minus(TIMEOUT)));
		queue.recoverStuck(TIMEOUT);
		assertThat(queue.claim(NotificationChannel.EMAIL, 1)).hasSize(1); // another server has it now
		Map<String, Object> before = stored(id);

		assertThat(queue.finish(lost)).isFalse();
		assertThat(queue.putBack(lost, now(), true)).isFalse();

		assertThat(stored(id)).isEqualTo(before).containsEntry("status", "PROCESSING");
	}

	@Test
	@DisplayName("a task that came back from a broker waits in the database again with every field")
	void enqueueAgain_savesTheTask() {
		DeliveryTask task = deliveryTask("{}", NotificationChannel.SMS);
		Instant later = now().plusSeconds(90);

		queue.enqueueAgain(task, later, true);

		assertRowMatchesTask(new DeliveryTask(task.taskId(), task.notificationId(), task.idempotencyKey(), task.userId(),
				task.channel(), task.type(), task.priority(), task.encryptedContext(), task.retryCount() + 1, task.createdAt(), later));
	}

	@Test
	@DisplayName("if the row has not been removed yet it is reused, and whoever was about to remove it no longer can")
	void enqueueAgain_whileTheRowIsStillClaimed() {
		UUID id = row().save(); // without a context, so that a missing one is covered too
		ClaimedTask forwarding = queue.claim(NotificationChannel.EMAIL, 1).getFirst();
		Instant later = now().plusSeconds(90);

		queue.enqueueAgain(forwarding.task(), later, true);

		assertThat(queue.finish(forwarding)).isFalse();
		assertThat(stored(id)).containsEntry("status", "QUEUED").containsEntry("claim_id", null)
				.containsEntry("retry_count", 1).containsEntry("available_at", Timestamp.from(later));
	}

	// ================================================================
	// 4. CONCURRENCY: SEVERAL SERVERS AT ONCE
	// ================================================================
	
	@Test
	@DisplayName("many threads claiming at once: every row is claimed exactly once")
	void concurrentClaims_everyRowClaimedExactlyOnce() throws InterruptedException {
		int rows = 100;
		int threads = 10;
		saveRows(rows);
		Queue<UUID> claimed = new ConcurrentLinkedQueue<>();
		Queue<Exception> errors = new ConcurrentLinkedQueue<>();
		CountDownLatch ready = new CountDownLatch(threads);
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(threads);
		
		try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
			for (int i = 0; i < threads; i++) {
				executor.submit(() -> {
					try {
						ready.countDown();
						start.await();
						List<UUID> batch;
						while (!(batch = claimedIds(3)).isEmpty()) {
							claimed.addAll(batch);
						}
					} catch (Exception e) {
						errors.add(e);
					} finally {
						done.countDown();
					}
				});
			}
			boolean allReady = ready.await(10, TimeUnit.SECONDS);
			start.countDown(); // before the check: a failed one would leave the others waiting forever
			assertTrue(allReady, "threads were not ready in time");
			assertTrue(done.await(60, TimeUnit.SECONDS), "threads did not finish in time");
		}
		
		assertThat(errors).isEmpty();
		assertThat(claimed).hasSize(rows).doesNotHaveDuplicates();
		assertThat(countWithStatus("PROCESSING")).isEqualTo(rows);
	}
	
	@Test
	@DisplayName("a claimer does not wait for rows another claimer has locked")
	void concurrentClaims_lockedRowsAreSkippedNotWaitedFor() throws Exception {
		UUID locked = row().priority(NotificationPriority.HIGH).save();
		UUID free = row().priority(NotificationPriority.LOW).save();
		
		try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
			List<UUID> claimed = new TransactionTemplate(transactionManager).execute(otherServer -> {
				jdbcTemplate.queryForList("SELECT id FROM notification_queue WHERE id = ? FOR UPDATE", locked);
				try {
					// The lock is held until this transaction ends, so a claim that waits for it times out here.
					return executor.submit(() -> claimedIds(10)).get(20, TimeUnit.SECONDS);
				} catch (Exception e) {
					throw new IllegalStateException(e);
				}
			});
			
			assertThat(claimed).containsExactly(free);
		}
	}
	
	// ================================================================
	// 5. STUCK-ROW RECOVERY: A SERVER DIED MID-DELIVERY
	// ================================================================
	
	@Test
	@DisplayName("a row PROCESSING for longer than the timeout goes back to QUEUED, with no claim")
	void recover_staleProcessingRow_returnsToQueued() {
		UUID id = processingSince(now().minus(TIMEOUT).minusSeconds(1));
		
		assertThat(queue.recoverStuck(TIMEOUT)).isEqualTo(1);
		
		assertThat(stored(id)).containsEntry("status", "QUEUED").containsEntry("claim_id", null);
	}
	
	@Test
	@DisplayName("a row PROCESSING for less than the timeout is left alone")
	void recover_freshProcessingRow_untouched() {
		UUID id = processingSince(now().minus(TIMEOUT).plusSeconds(1));
		Map<String, Object> before = stored(id);
		
		assertThat(queue.recoverStuck(TIMEOUT)).isZero();
		
		assertThat(stored(id)).isEqualTo(before);
	}
	
	@Test
	@DisplayName("a row PROCESSING for exactly the timeout counts as stuck")
	void recover_exactlyAtTimeout_isRecovered() {
		UUID id = processingSince(now().minus(TIMEOUT));
		
		assertThat(queue.recoverStuck(TIMEOUT)).isEqualTo(1);
		
		assertThat(stored(id)).containsEntry("status", "QUEUED");
	}
	
	@Test
	@DisplayName("a recovered row can be claimed again")
	void recover_thenClaim_rowIsClaimable() {
		UUID id = processingSince(now().minus(TIMEOUT));
		
		queue.recoverStuck(TIMEOUT);
		
		assertThat(claimedIds(10)).containsExactly(id);
	}
	
	@Test
	@DisplayName("recovery adds one to retry_count, so a task that keeps crashing its server can be stopped")
	void recover_incrementsRetryCount() {
		UUID id = processingSince(now().minus(TIMEOUT));
		
		queue.recoverStuck(TIMEOUT);
		
		assertThat(stored(id)).containsEntry("retry_count", 1);
	}
	
	@Test
	@DisplayName("recovery sets updated_at to the Clock's time")
	void recover_setsUpdatedAtFromClock() {
		UUID id = processingSince(now().minus(TIMEOUT));
		
		queue.recoverStuck(TIMEOUT);
		
		assertThat(stored(id)).containsEntry("updated_at", Timestamp.from(now()));
	}
	
	@Test
	@DisplayName("recovery does not touch rows that are not PROCESSING, however old they are")
	void recover_onlyTouchesStaleProcessingRows() {
		Instant longAgo = now().minus(Duration.ofDays(30));
		for (NotificationStatus status : NotificationStatus.values()) {
			if (status != NotificationStatus.PROCESSING) {
				row().status(status).updatedAt(longAgo).save();
			}
		}
		
		assertThat(queue.recoverStuck(TIMEOUT)).isZero();
		
		assertThat(jdbcTemplate.queryForList("SELECT DISTINCT updated_at FROM notification_queue", Timestamp.class))
				.containsExactly(Timestamp.from(longAgo));
	}
	
	@Test
	@DisplayName("a timeout of zero or less is rejected: it would take tasks away while they are being sent")
	void recover_invalidTimeout_rejected() {
		assertThrows(IllegalArgumentException.class, () -> queue.recoverStuck(Duration.ZERO));
		assertThrows(IllegalArgumentException.class, () -> queue.recoverStuck(Duration.ofSeconds(-1)));
	}
	
	// ================================================================
	// 6. WHO HOLDS A TASK
	// ================================================================
	
	@Test
	@DisplayName("refreshing a claim that still holds restarts the stuck timeout")
	void refresh_ownClaim_restartsTheTimeout() {
		UUID id = row().save();
		ClaimedTask claimed = queue.claim(NotificationChannel.EMAIL, 1).getFirst();
		setUpdatedAt(id, now().minus(TIMEOUT));
		
		assertThat(queue.refreshClaim(claimed)).isTrue();
		
		assertThat(stored(id)).containsEntry("updated_at", Timestamp.from(now()));
		assertThat(queue.recoverStuck(TIMEOUT)).isZero();
	}
	
	@Test
	@DisplayName("a slow server that wakes up after its task was given to another one no longer holds it")
	void refresh_afterAnotherServerTookTheTask_fails() {
		UUID id = row().save();
		ClaimedTask slowServer = queue.claim(NotificationChannel.EMAIL, 1).getFirst();
		setUpdatedAt(id, now().minus(TIMEOUT));
		queue.recoverStuck(TIMEOUT);
		ClaimedTask otherServer = queue.claim(NotificationChannel.EMAIL, 1).getFirst();
		
		assertThat(otherServer.task().taskId()).isEqualTo(slowServer.task().taskId());
		assertThat(queue.refreshClaim(slowServer)).isFalse();
		assertThat(queue.refreshClaim(otherServer)).isTrue();
	}
	
	@Test
	@DisplayName("a claim no longer holds once its task is back in the queue, or gone")
	void refresh_afterRecoveryOrDeletion_fails() {
		UUID id = row().save();
		ClaimedTask claimed = queue.claim(NotificationChannel.EMAIL, 1).getFirst();
		setUpdatedAt(id, now().minus(TIMEOUT));
		queue.recoverStuck(TIMEOUT);
		
		assertThat(queue.refreshClaim(claimed)).isFalse();
		
		jdbcTemplate.update("DELETE FROM notification_queue");
		assertThat(queue.refreshClaim(claimed)).isFalse();
	}
	
	// ================================================================
	// HELPERS
	// ================================================================
	
	private Instant now() {
		return clock.instant();
	}
	
	private List<UUID> claimedIds(int batchSize) {
		return queue.claim(NotificationChannel.EMAIL, batchSize).stream().map(claimed -> claimed.task().taskId()).toList();
	}
	
	private Map<String, Object> stored(UUID id) {
		return jdbcTemplate.queryForMap("SELECT * FROM notification_queue WHERE id = ?", id);
	}
	
	private int countWithStatus(String status) {
		Integer count = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM notification_queue WHERE status = ?", Integer.class, status);
		return count == null ? 0 : count;
	}
	
	private void setUpdatedAt(UUID id, Instant updatedAt) {
		jdbcTemplate.update("UPDATE notification_queue SET updated_at = ? WHERE id = ?", Timestamp.from(updatedAt), id);
	}
	
	private void saveRows(int count) {
		for (int i = 0; i < count; i++) {
			row().save();
		}
	}
	
	private UUID processingSince(Instant updatedAt) {
		UUID id = row().status(NotificationStatus.PROCESSING).updatedAt(updatedAt).save();
		jdbcTemplate.update("UPDATE notification_queue SET claim_id = ? WHERE id = ?", UUID.randomUUID(), id);
		return id;
	}
	
	private Row row() {
		return new Row();
	}
	
	/** Writes raw rows, so these tests do not depend on the entity they exercise. */
	private final class Row {
		private NotificationStatus status = NotificationStatus.QUEUED;
		private NotificationPriority priority = NotificationPriority.HIGH;
		private NotificationChannel channel = NotificationChannel.EMAIL;
		private int retryCount = 0;
		private Instant availableAt = now();
		private Instant updatedAt = now();
		
		Row status(NotificationStatus value) { status = value; return this; }
		Row priority(NotificationPriority value) { priority = value; return this; }
		Row channel(NotificationChannel value) { channel = value; return this; }
		Row retryCount(int value) { retryCount = value; return this; }
		Row availableAt(Instant value) { availableAt = value; return this; }
		Row updatedAt(Instant value) { updatedAt = value; return this; }
		
		UUID save() {
			UUID id = UUID.randomUUID();
			jdbcTemplate.update("""
					INSERT INTO notification_queue (id, notification_id, idempotency_key, user_id, channel, type,
					    priority, status, retry_count, available_at, created_at, updated_at)
					VALUES (?, ?, ?, 'user-1', ?, 'OTP', ?, ?, ?, ?, ?, ?)
					""", id, UUID.randomUUID(), "key-" + id, channel.name(), priority.name(), status.name(), retryCount,
					Timestamp.from(availableAt), Timestamp.from(now()), Timestamp.from(updatedAt));
			return id;
		}
	}
}
