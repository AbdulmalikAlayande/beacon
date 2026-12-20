package io.github.abdulmalikalayande.beacon.core.service;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;
import io.github.abdulmalikalayande.beacon.api.dto.NotificationPreference;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationPriority;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationStatus;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationType;
import io.github.abdulmalikalayande.beacon.api.exception.DuplicateNotificationException;
import io.github.abdulmalikalayande.beacon.api.exception.NotificationException;
import io.github.abdulmalikalayande.beacon.api.port.DeduplicationStore;
import io.github.abdulmalikalayande.beacon.api.request.NotificationRequest;
import io.github.abdulmalikalayande.beacon.api.service.NotificationService;
import io.github.abdulmalikalayande.beacon.api.spi.UserPreferenceResolver;
import io.github.abdulmalikalayande.beacon.core.config.BeaconCoreTestConfig;
import io.github.abdulmalikalayande.beacon.core.crypto.AesGcmContextEncryptor;
import io.github.abdulmalikalayande.beacon.core.crypto.ContextEncryptor;
import io.github.abdulmalikalayande.beacon.core.dedup.DefaultDeduplicationStore;
import io.github.abdulmalikalayande.beacon.core.dedup.JdbcDeduplicationStore;
import io.github.abdulmalikalayande.beacon.core.defaults.DefaultNotificationTypeRegistry;
import io.github.abdulmalikalayande.beacon.core.entity.DeliveryTaskEntity;
import io.github.abdulmalikalayande.beacon.core.delivery.DeliveryResult;
import io.github.abdulmalikalayande.beacon.core.expansion.RequestExpander;
import io.github.abdulmalikalayande.beacon.core.poller.PollerSettings;
import io.github.abdulmalikalayande.beacon.core.poller.QueuePoller;
import io.github.abdulmalikalayande.beacon.core.queue.DatabaseNotificationQueue;
import io.github.abdulmalikalayande.beacon.core.repository.DeliveryTaskRepository;
import io.github.abdulmalikalayande.beacon.core.repository.NotificationRequestRepository;
import io.github.abdulmalikalayande.beacon.core.repository.NotificationRequestWriter;
import io.github.abdulmalikalayande.beacon.core.repository.NotificationStatusRepository;
import io.github.abdulmalikalayande.beacon.core.resilience.RetryPolicy;
import jakarta.persistence.EntityManager;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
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
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel.EMAIL;
import static io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel.SMS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code send()} inside a host's transaction, against a real PostgreSQL. The host's own work is stood
 * in for by a row in {@code host_work}.
 *
 * <p>The transactions really commit, so the slice's own per-test transaction is switched off and the
 * tables are cleared before and after each test.
 */
@DataJpaTest
@TestPropertySource(locations = "classpath:application-test.properties")
@Import(BeaconCoreTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("send(): the notification and the host's work are saved together, or not at all")
class SendTransactionTest {

	private static ValidatorFactory validatorFactory;

	@Autowired private Clock clock;
	@Autowired private JdbcTemplate jdbcTemplate;
	@Autowired private PlatformTransactionManager transactionManager;
	@Autowired private EntityManager entityManager;
	@Autowired private NotificationRequestRepository requests;
	@Autowired private NotificationStatusRepository statuses;
	@Autowired private DeliveryTaskRepository tasks;

	private final ContextEncryptor contextEncryptor = new AesGcmContextEncryptor(new byte[32]);
	private TransactionTemplate host;
	private NotificationService service;

	@BeforeAll
	static void openValidatorFactory() {
		validatorFactory = Validation.buildDefaultValidatorFactory();
	}

	@AfterAll
	static void closeValidatorFactory() {
		validatorFactory.close();
	}

	@BeforeEach
	void setUp() {
		jdbcTemplate.execute("DROP TABLE IF EXISTS host_work");
		jdbcTemplate.execute("CREATE TABLE host_work (id INT)");
		clearTables();
		host = new TransactionTemplate(transactionManager);
		service = serviceUsing(new JdbcDeduplicationStore(jdbcTemplate));
	}

	@AfterEach
	void tearDown() {
		clearTables();
		jdbcTemplate.execute("DROP TABLE IF EXISTS host_work");
	}

	// ---- together, or not at all ----

	@Test
	@DisplayName("when the host commits, one request row is saved with everything the host gave")
	void hostCommits_requestIsSaved() {
		Instant scheduledAt = clock.instant().plus(Duration.ofDays(1));
		NotificationRequest request = new NotificationRequest("key-1", "user-1", NotificationType.PAYMENT_RECEIPT,
				NotificationPriority.HIGH, List.of(EMAIL, SMS, EMAIL), Map.of("name", "Ada"), scheduledAt);

		host.executeWithoutResult(status -> service.send(request));

		Map<String, Object> row = jdbcTemplate.queryForMap("SELECT * FROM notification_request");
		Timestamp now = Timestamp.from(clock.instant());
		assertThat(row).containsEntry("notification_id", NotificationServiceImplementation.uuidFrom("key-1"))
				.containsEntry("idempotency_key", "key-1").containsEntry("user_id", "user-1")
				.containsEntry("type", "PAYMENT_RECEIPT").containsEntry("priority", "HIGH")
				.containsEntry("preferred_channels", "EMAIL,SMS").containsEntry("scheduled_at", Timestamp.from(scheduledAt))
				.containsEntry("requested_at", now).containsEntry("available_at", now).containsEntry("updated_at", now)
				.containsEntry("status", "PENDING").containsEntry("retry_count", 0).containsEntry("failure_reason", null);
	}

	@Test
	@DisplayName("the context is stored encrypted, and decrypts back to the original")
	void context_isStoredEncrypted() {
		service.send(request("key-1"));

		String stored = jdbcTemplate.queryForObject("SELECT encrypted_context FROM notification_request", String.class);

		assertThat(stored).doesNotContain("Ada");
		assertThat(contextEncryptor.decrypt(stored)).isEqualTo(Map.of("name", "Ada"));
	}

	@Test
	@DisplayName("what the host leaves out is stored as missing, not guessed")
	void missingValues_areStoredAsNull() {
		service.send(new NotificationRequest("key-1", "user-1", NotificationType.OTP, null, List.of(), null, null));

		assertThat(jdbcTemplate.queryForMap("SELECT priority, preferred_channels, encrypted_context, scheduled_at FROM notification_request"))
				.containsEntry("priority", null).containsEntry("preferred_channels", null)
				.containsEntry("encrypted_context", null).containsEntry("scheduled_at", null);
	}

	@Test
	@DisplayName("nobody else sees the request until the host commits, so the poller cannot send it too early")
	void beforeTheCommit_nobodyElseSeesTheRequest() {
		TransactionTemplate someoneElse = new TransactionTemplate(transactionManager);
		someoneElse.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

		host.executeWithoutResult(status -> {
			service.send(request("key-1"));
			assertThat(someoneElse.<Integer>execute(other -> count("notification_request"))).isZero();
		});

		assertThat(count("notification_request")).isEqualTo(1);
	}

	@Test
	@DisplayName("when the host's work fails, no request is saved, and the same key can be sent again")
	void hostFails_nothingIsSaved_andTheKeyIsFree() {
		assertThatThrownBy(() -> host.executeWithoutResult(status -> {
			service.send(request("key-1"));
			throw new IllegalStateException("payment failed");
		})).hasMessage("payment failed");
		assertNothingSaved();

		host.executeWithoutResult(status -> service.send(request("key-1")));

		assertThat(count("notification_request")).isEqualTo(1);
	}

	@Test
	@DisplayName("when the host marks its transaction for rollback, no request is saved")
	void hostRollsBack_nothingIsSaved() {
		host.executeWithoutResult(status -> {
			service.send(request("key-1"));
			status.setRollbackOnly();
		});

		assertNothingSaved();
	}

	@Test
	@DisplayName("without a transaction, the request is saved at once")
	void withoutATransaction_savedAtOnce() {
		service.send(request("key-1"));

		assertThat(count("notification_request")).isEqualTo(1);
	}

	@Test
	@DisplayName("if the server dies right after the host's commit, the notification is still turned into tasks")
	void crashAfterTheCommit_losesNothing() {
		host.executeWithoutResult(status -> service.send(request("key-1")));

		// Nothing of the server that sent it is left: only the database. Another server takes over.
		expander(new DatabaseNotificationQueue(clock, tasks, transactionManager)).expandReady(10);

		assertThat(jdbcTemplate.queryForList("SELECT idempotency_key || ' ' || channel FROM notification_queue", String.class))
				.containsExactly("key-1 SMS");
	}

	// ---- duplicates ----

	@Test
	@DisplayName("a duplicate is rejected, and the host can catch that and still commit its own work")
	void duplicate_isRejected_hostWorkIsKept() {
		service.send(request("key-1"));

		host.executeWithoutResult(status -> {
			hostWork();
			assertThatThrownBy(() -> service.send(request("key-1"))).isInstanceOf(DuplicateNotificationException.class);
			hostWork();
		});

		assertThat(count("host_work")).isEqualTo(2);
		assertThat(count("notification_request")).isEqualTo(1);
	}

	@Test
	@DisplayName("the same key twice in one transaction: the first stays, the second is rejected")
	void duplicateInTheSameTransaction_firstOneStays() {
		host.executeWithoutResult(status -> {
			service.send(request("key-1"));
			assertThatThrownBy(() -> service.send(request("key-1"))).isInstanceOf(DuplicateNotificationException.class);
		});

		assertThat(count("notification_request")).isEqualTo(1);
	}

	@Test
	@DisplayName("a duplicate of a request that was already expanded leaves no row behind, and the host's work is kept")
	void duplicateOfAnExpandedRequest_rowIsTakenBackOut() {
		service.send(request("key-1"));
		jdbcTemplate.update("DELETE FROM notification_request"); // what expanding does

		host.executeWithoutResult(status -> {
			hostWork();
			assertThatThrownBy(() -> service.send(request("key-1"))).isInstanceOf(DuplicateNotificationException.class);
		});

		assertThat(count("notification_request")).isZero();
		assertThat(count("host_work")).isEqualTo(1);
	}

	@Test
	@DisplayName("a key that the store has forgotten is still rejected while its request is waiting")
	void forgottenKey_isStillRejectedWhileTheRequestWaits() {
		serviceUsing(new DefaultDeduplicationStore(clock)).send(request("key-1"));

		assertThatThrownBy(() -> serviceUsing(new DefaultDeduplicationStore(clock)).send(request("key-1")))
				.isInstanceOf(DuplicateNotificationException.class);
		assertThat(count("notification_request")).isEqualTo(1);
	}

	@Test
	@DisplayName("20 threads sending the same key: exactly one succeeds and one request is saved")
	void sameKeyRace_oneWins() throws InterruptedException {
		int threads = 20;
		AtomicInteger accepted = new AtomicInteger();
		AtomicInteger rejected = new AtomicInteger();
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
						host.executeWithoutResult(status -> service.send(request("key-1")));
						accepted.incrementAndGet();
					} catch (DuplicateNotificationException e) {
						rejected.incrementAndGet();
					} catch (Exception e) {
						errors.add(e);
					} finally {
						done.countDown();
					}
				});
			}
			boolean allReady = ready.await(20, TimeUnit.SECONDS);
			start.countDown(); // before the check: a failed one would leave the others waiting forever
			assertThat(allReady).isTrue();
			assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
		}

		assertThat(errors).isEmpty();
		assertThat(accepted).hasValue(1);
		assertThat(rejected).hasValue(threads - 1);
		assertThat(count("notification_request")).isEqualTo(1);
	}

	// ---- Beacon's failures and the host's work ----

	@Test
	@DisplayName("a database error in Beacon fails the host's commit loudly, even if the host swallows it")
	void databaseError_failsTheCommitLoudly() {
		DeduplicationStore broken = mock(DeduplicationStore.class);
		doThrowDatabaseError(broken);
		NotificationService failing = serviceUsing(broken);

		assertThatThrownBy(() -> host.executeWithoutResult(status -> {
			hostWork();
			assertThatThrownBy(() -> failing.send(request("key-1"))).isInstanceOf(NotificationException.class);
		})).as("PostgreSQL has already given up on this transaction; without this the host would think it was saved")
				.isInstanceOf(UnexpectedRollbackException.class);

		assertThat(count("host_work")).isZero();
		assertNothingSaved();
	}

	@Test
	@DisplayName("a failure outside the database, such as Redis being down, leaves the host free to go on without the notification")
	void otherFailure_hostWorkIsKept() {
		DeduplicationStore redisIsDown = mock(DeduplicationStore.class);
		doThrow(new IllegalStateException("no connection to Redis")).when(redisIsDown).markSeen(anyString());
		NotificationService failing = serviceUsing(redisIsDown);

		host.executeWithoutResult(status -> {
			hostWork();
			assertThatThrownBy(() -> failing.send(request("key-1"))).isInstanceOf(IllegalStateException.class);
		});

		assertThat(count("host_work")).isEqualTo(1);
		assertThat(count("notification_request")).as("a failed send must not go out after all").isZero();
	}

	@Test
	@DisplayName("a failure without a host transaction saves nothing")
	void failureWithoutAHostTransaction_savesNothing() {
		DeduplicationStore redisIsDown = mock(DeduplicationStore.class);
		doThrow(new IllegalStateException("no connection to Redis")).when(redisIsDown).markSeen(anyString());

		assertThatThrownBy(() -> serviceUsing(redisIsDown).send(request("key-1"))).isInstanceOf(IllegalStateException.class);

		assertThat(count("notification_request")).isZero();
	}

	@Test
	@DisplayName("a date PostgreSQL cannot store is rejected before it can break the host's transaction")
	void impossibleDate_isRejectedBeforeTheDatabase() {
		host.executeWithoutResult(status -> {
			hostWork();
			for (String date : List.of("+300000-01-01T00:00:00Z", "+10000-01-01T00:00:00Z", "-5000-01-01T00:00:00Z")) {
				NotificationRequest request = new NotificationRequest("key-1", "user-1", NotificationType.OTP, null, null, null, Instant.parse(date));
				assertThatThrownBy(() -> service.send(request)).as(date).isInstanceOf(ConstraintViolationException.class);
			}
		});

		assertThat(count("host_work")).isEqualTo(1);
		assertNothingSaved();
	}

	@Test
	@DisplayName("sending does not save the host's own unfinished entities early")
	void hostsEntities_areNotFlushed() {
		host.executeWithoutResult(status -> {
			DeliveryTaskEntity unfinished = new DeliveryTaskEntity(); // any entity will do; saving this one now would fail
			unfinished.setId(UUID.randomUUID());
			unfinished.setIdempotencyKey("x".repeat(300));
			unfinished.setNotificationId(UUID.randomUUID());
			unfinished.setUserId("user-1");
			unfinished.setChannel(SMS);
			unfinished.setType(NotificationType.OTP);
			unfinished.setPriority(NotificationPriority.HIGH);
			unfinished.setStatus(NotificationStatus.QUEUED);
			unfinished.setAvailableAt(clock.instant());
			unfinished.setCreatedAt(clock.instant());
			unfinished.setUpdatedAt(clock.instant());
			entityManager.persist(unfinished);

			assertThatCode(() -> service.send(request("key-1"))).doesNotThrowAnyException();
			assertThat(count("notification_request")).isEqualTo(1);
			status.setRollbackOnly(); // the host's own commit would fail, which is not what this is about
		});
	}

	@Test
	@DisplayName("if the host's transaction belongs to another database, Beacon cannot join it, and says so once")
	void foreignTransaction_isReportedOnce(CapturedOutput output) {
		TransactionTemplate otherDatabase = new TransactionTemplate(new UnrelatedTransactionManager());

		otherDatabase.executeWithoutResult(status -> {
			service.send(request("key-1"));
			service.send(request("key-2"));
		});

		assertThat(count("notification_request")).isEqualTo(2);
		assertThat(output.getAll().split("not part of it", -1)).as("one warning").hasSize(2);
	}

	// ---- the whole way ----

	@Test
	@DisplayName("from send() through the poller to the handler, which can read the original context")
	void fromSendToTheHandler() {
		Queue<DeliveryTask> delivered = new ConcurrentLinkedQueue<>();
		DatabaseNotificationQueue queue = new DatabaseNotificationQueue(clock, tasks, transactionManager);
		QueuePoller poller = new QueuePoller(queue, expander(queue), task -> {
			delivered.add(task);
			return DeliveryResult.finished();
		}, new PollerSettings(Duration.ofMillis(50),
				Duration.ofMillis(10), 50, Duration.ofSeconds(2), Map.of(), Duration.ofMinutes(5), Duration.ofSeconds(20)));
		poller.start();
		try {
			host.executeWithoutResult(status -> service.send(request("key-1")));

			await().atMost(Duration.ofSeconds(60)).until(() -> !delivered.isEmpty());
		} finally {
			poller.stop();
		}

		assertThat(delivered).singleElement().satisfies(task -> {
			assertThat(task.channel()).isEqualTo(SMS);
			assertThat(contextEncryptor.decrypt(task.encryptedContext())).isEqualTo(Map.of("name", "Ada"));
		});
	}

	// ---- helpers ----

	private NotificationService serviceUsing(DeduplicationStore store) {
		return new NotificationServiceImplementation(clock, validatorFactory.getValidator(), contextEncryptor, store,
				new NotificationRequestWriter(jdbcTemplate), transactionManager);
	}

	private RequestExpander expander(DatabaseNotificationQueue queue) {
		UserPreferenceResolver resolver = mock(UserPreferenceResolver.class);
		when(resolver.resolve(any())).thenReturn(new NotificationPreference("user-1", null, "+2348012345678", null,
				Set.of(NotificationChannel.SMS), "Africa/Lagos", null, null));
		return new RequestExpander(clock, transactionManager, requests, statuses, queue, resolver,
				new DefaultNotificationTypeRegistry(), new RetryPolicy());
	}

	private static NotificationRequest request(String key) {
		return new NotificationRequest(key, "user-1", NotificationType.OTP, NotificationPriority.HIGH,
				Collections.emptyList(), Map.of("name", "Ada"), null);
	}

	private void doThrowDatabaseError(DeduplicationStore store) {
		doAnswer(call -> {
			try {
				jdbcTemplate.execute("SELECT * FROM no_such_table");
			} catch (Exception e) {
				throw new NotificationException("could not check the key", e);
			}
			return null;
		}).when(store).markSeen(anyString());
	}

	private void hostWork() {
		jdbcTemplate.update("INSERT INTO host_work (id) VALUES (1)");
	}

	private void assertNothingSaved() {
		assertThat(count("notification_request")).isZero();
		assertThat(count("deduplication_store")).isZero();
	}

	private int count(String table) {
		Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
		return count == null ? 0 : count;
	}

	private void clearTables() {
		for (String table : List.of("notification_request", "notification_queue", "notification_status", "deduplication_store")) {
			jdbcTemplate.update("DELETE FROM " + table);
		}
	}

	/** A transaction that has nothing to do with Beacon's database, like one for a message broker. */
	private static final class UnrelatedTransactionManager extends AbstractPlatformTransactionManager {
		@Override protected Object doGetTransaction() { return new Object(); }
		@Override protected void doBegin(Object transaction, TransactionDefinition definition) { }
		@Override protected void doCommit(DefaultTransactionStatus status) { }
		@Override protected void doRollback(DefaultTransactionStatus status) { }
		@Override protected Object doSuspend(Object transaction) { return new Object(); }
		@Override protected void doResume(Object transaction, Object suspendedResources) { }
	}
}
