package io.github.abdulmalikalayande.beacon.core.service;


import io.github.abdulmalikalayande.beacon.api.dto.NotificationStatusRecord;
import io.github.abdulmalikalayande.beacon.api.exception.DuplicateNotificationException;
import io.github.abdulmalikalayande.beacon.api.port.DeduplicationStore;
import io.github.abdulmalikalayande.beacon.api.request.BatchNotificationRequest;
import io.github.abdulmalikalayande.beacon.api.request.NotificationRequest;
import io.github.abdulmalikalayande.beacon.api.response.NotificationResponse;
import io.github.abdulmalikalayande.beacon.api.service.NotificationService;
import io.github.abdulmalikalayande.beacon.core.crypto.ContextEncryptor;
import io.github.abdulmalikalayande.beacon.core.repository.NotificationRequestWriter;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.github.abdulmalikalayande.beacon.api.enums.NotificationStatus.CREATED;

/**
 * Accepts notifications. {@link #send} saves one request row in the host's own transaction, so the
 * request exists if and only if the host's work was committed. The queue poller does the rest.
 *
 * <p>Beacon is a guest in that transaction, which leads to two rules:
 * <ul>
 *   <li>A duplicate, or a failure outside the database, must not cost the host its work. Such an
 *       exception is carried out of the transaction template and thrown afterwards, because the
 *       template marks the host's whole transaction for rollback when one passes through it.</li>
 *   <li>A database error already has cost the host its work. The transaction is then marked for
 *       rollback, so that the host's commit fails instead of reporting success for nothing.</li>
 * </ul>
 */
public class NotificationServiceImplementation implements NotificationService {
	
	private static final Logger log = LoggerFactory.getLogger(NotificationServiceImplementation.class);
	private static final Instant EARLIEST_DATE = Instant.parse("0001-01-01T00:00:00Z");
	private static final Instant LATEST_DATE = Instant.parse("9999-12-31T23:59:59Z");
	
	private final Clock clock;
	private final Validator validator;
	private final ContextEncryptor contextEncryptor;
	private final DeduplicationStore deduplicationStore;
	private final NotificationRequestWriter requests;
	private final TransactionTemplate transaction;
	private final AtomicBoolean foreignTransactionReported = new AtomicBoolean();
	
	public NotificationServiceImplementation(Clock clock, Validator validator, ContextEncryptor contextEncryptor,
											 DeduplicationStore deduplicationStore, NotificationRequestWriter requests,
											 PlatformTransactionManager transactionManager) {
		this.clock = clock;
		this.validator = validator;
		this.contextEncryptor = contextEncryptor;
		this.deduplicationStore = deduplicationStore;
		this.requests = requests;
		this.transaction = new TransactionTemplate(transactionManager); // joins the host's, or opens its own
	}
	
	@Override
	public NotificationResponse send(NotificationRequest request) {
		validate(request);
		UUID notificationId = uuidFrom(request.idempotencyKey());
		String encryptedContext = contextEncryptor.encrypt(request.context());
		Instant requestedAt = clock.instant();
		
		boolean hostHasTransaction = TransactionSynchronizationManager.isActualTransactionActive();
		RuntimeException failure = transaction.execute(status -> {
			if (hostHasTransaction && status.isNewTransaction()) {
				reportForeignTransaction();
			}
			RuntimeException failed = save(notificationId, request, encryptedContext, requestedAt);
			if (failed != null && (status.isNewTransaction() || !requests.transactionIsUsable())) {
				status.setRollbackOnly();
			}
			return failed;
		});
		if (failure != null) {
			throw failure;
		}
		return new NotificationResponse(notificationId.toString(), request.idempotencyKey(), CREATED, requestedAt);
	}
	
	/**
	 * Saves the request first and claims its key second. A store outside the database cannot release a
	 * key again, so with the other order a failed save would use up the key for nothing.
	 *
	 * @return what went wrong, or null
	 */
	private RuntimeException save(UUID notificationId, NotificationRequest request, String encryptedContext, Instant requestedAt) {
		try {
			if (!requests.insert(notificationId, request, encryptedContext, requestedAt)) {
				return new DuplicateNotificationException(request.idempotencyKey());
			}
		} catch (RuntimeException e) {
			return e;
		}
		try {
			deduplicationStore.markSeen(request.idempotencyKey());
			return null;
		} catch (RuntimeException e) {
			takeBack(notificationId, e);
			return e;
		}
	}
	
	private void takeBack(UUID notificationId, RuntimeException reason) {
		try {
			requests.delete(notificationId);
		} catch (RuntimeException e) { // the transaction is lost, and the row with it
			reason.addSuppressed(e);
		}
	}
	
	/** Rejects what PostgreSQL cannot store, because an error there would cost the host its transaction. */
	private void validate(NotificationRequest request) {
		Set<ConstraintViolation<NotificationRequest>> violations = validator.validate(request);
		if (!violations.isEmpty()) {
			throw new ConstraintViolationException(violations);
		}
		Instant scheduledAt = request.scheduledAt();
		if (scheduledAt != null && (scheduledAt.isBefore(EARLIEST_DATE) || scheduledAt.isAfter(LATEST_DATE))) {
			throw new ConstraintViolationException("scheduledAt must be between the years 1 and 9999", Set.of());
		}
	}
	
	private void reportForeignTransaction() {
		if (foreignTransactionReported.compareAndSet(false, true)) {
			log.warn("send() was called in a transaction that does not belong to Beacon's database. The notification is "
					+ "not part of it, and goes out even if that transaction is rolled back. This is reported only once.");
		}
	}
	
	@Override
	public NotificationResponse sendBatch(BatchNotificationRequest request) {
		throw new UnsupportedOperationException("Batch sends are not supported yet");
	}
	
	@Override
	public NotificationStatusRecord getStatus(String notificationId) {
		throw new UnsupportedOperationException("Status lookup is not supported yet");
	}
	
	@Override
	public void cancelScheduled(String notificationId) {
		throw new UnsupportedOperationException("Cancelling a scheduled notification is not supported yet");
	}
	
	public static UUID uuidFrom(String idempotencyKey) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] hash = md.digest(idempotencyKey.getBytes(StandardCharsets.UTF_8));
			
			long msb = 0;
			long lsb = 0;
			for (int i = 0; i < 8; i++) {
				msb = (msb << 8) | (hash[i] & 0xffL);
			}
			for (int i = 8; i < 16; i++) {
				lsb = (lsb << 8) | (hash[i] & 0xffL);
			}
			
			// UUID version/variant bits to make it a standard UUID
			msb &= 0xffffffffffff0fffL;
			msb |= 0x0000000000004000L; // version 4 style
			lsb &= 0x3fffffffffffffffL;
			lsb |= 0x8000000000000000L; // IETF variant
			
			return new UUID(msb, lsb);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}
}
