package io.github.abdulmalikalayande.beacon.core.expansion;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;
import io.github.abdulmalikalayande.beacon.api.dto.NotificationPreference;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationPriority;
import io.github.abdulmalikalayande.beacon.api.spi.NotificationTypeRegistry;
import io.github.abdulmalikalayande.beacon.api.spi.UserPreferenceResolver;
import io.github.abdulmalikalayande.beacon.core.entity.NotificationRequestEntity;
import io.github.abdulmalikalayande.beacon.core.entity.NotificationStatusEntity;
import io.github.abdulmalikalayande.beacon.core.entity.RequestStatus;
import io.github.abdulmalikalayande.beacon.core.schedule.QuietHoursPolicy;
import io.github.abdulmalikalayande.beacon.core.queue.DatabaseNotificationQueue;
import io.github.abdulmalikalayande.beacon.core.repository.NotificationRequestRepository;
import io.github.abdulmalikalayande.beacon.core.repository.NotificationStatusRepository;
import io.github.abdulmalikalayande.beacon.core.resilience.RetryPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Turns saved requests into delivery tasks: one task and one status row for each channel.
 *
 * <p>Each request is locked, expanded and deleted in one transaction of its own. Either all of its
 * tasks exist and the request is gone, or nothing changed. The lock lasts until that transaction
 * ends, so two servers never expand the same request.
 *
 * <p>If an expansion fails, its transaction is rolled back and the failure is recorded in a second
 * one, because PostgreSQL accepts nothing more in a transaction that met an error.
 */
public class RequestExpander {

	static final String UNKNOWN_USER = "UNKNOWN_USER";
	static final String NO_CHANNEL = "NO_CHANNEL";
	static final String DUPLICATE_KEY = "DUPLICATE_KEY";

	private static final Logger log = LoggerFactory.getLogger(RequestExpander.class);

	private final Clock clock;
	private final TransactionTemplate ownTransaction;
	private final NotificationRequestRepository requests;
	private final NotificationStatusRepository statuses;
	/** Always the database, also when a broker delivers: a message a broker has taken cannot be rolled back. */
	private final DatabaseNotificationQueue queue;
	private final UserPreferenceResolver userPreferenceResolver;
	private final NotificationTypeRegistry typeRegistry;
	private final RetryPolicy retryPolicy;
	private final QuietHoursPolicy quietHoursPolicy = new QuietHoursPolicy();

	public RequestExpander(Clock clock, PlatformTransactionManager transactionManager,
						   NotificationRequestRepository requests, NotificationStatusRepository statuses,
						   DatabaseNotificationQueue queue, UserPreferenceResolver userPreferenceResolver,
						   NotificationTypeRegistry typeRegistry, RetryPolicy retryPolicy) {
		this.clock = clock;
		this.ownTransaction = new TransactionTemplate(transactionManager);
		this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		this.requests = requests;
		this.statuses = statuses;
		this.queue = queue;
		this.userPreferenceResolver = userPreferenceResolver;
		this.typeRegistry = typeRegistry;
		this.retryPolicy = retryPolicy;
	}

	/**
	 * Expands requests that are ready, the most urgent first, until none is left or the batch is full.
	 * One failing request does not stop the others.
	 *
	 * @return how many requests were handled, the failed ones included
	 */
	public int expandReady(int batchSize) {
		if (batchSize < 1) {
			throw new IllegalArgumentException("batchSize must be at least 1");
		}
		int handled = 0;
		while (handled < batchSize && expandNext()) {
			handled++;
		}
		return handled;
	}

	/** @return false when no request is ready */
	private boolean expandNext() {
		Attempt attempt = new Attempt();
		try {
			ownTransaction.executeWithoutResult(transaction -> {
				Optional<NotificationRequestEntity> next = requests.lockNextReady(clock.instant());
				next.ifPresent(request -> {
					attempt.startedFor(request);
					expand(request);
				});
			});
		} catch (RuntimeException e) {
			if (attempt.notificationId == null) {
				throw e; // the database itself failed: there is no request to blame
			}
			recordFailure(attempt, e);
		}
		return attempt.notificationId != null;
	}

	private void expand(NotificationRequestEntity request) {
		if (statuses.existsByIdempotencyKey(request.getIdempotencyKey())) {
			close(request, RequestStatus.REJECTED, DUPLICATE_KEY);
			return;
		}
		NotificationPreference preference = userPreferenceResolver.resolve(request.getUserId());
		if (preference == null) {
			close(request, RequestStatus.FAILED, UNKNOWN_USER);
			return;
		}
		Set<NotificationChannel> channels = channelsFor(request, preference);
		if (channels.isEmpty()) {
			close(request, RequestStatus.FAILED, NO_CHANNEL);
			return;
		}

		for (NotificationChannel channel : channels) {
			DeliveryTask task = taskFor(request, channel, preference);
			queue.enqueue(task);
			statuses.save(NotificationStatusEntity.fromTask(task, clock));
		}
		requests.delete(request);
		log.info("Expanded notification {} into {} tasks", request.getNotificationId(), channels.size());
	}

	private Set<NotificationChannel> channelsFor(NotificationRequestEntity request, NotificationPreference preference) {
		Set<NotificationChannel> channels = EnumSet.noneOf(NotificationChannel.class);
		List<NotificationChannel> requested = request.getPreferredChannels();
		channels.addAll(requested.isEmpty() ? typeRegistry.getSupportedChannels(request.getType()) : requested);
		channels.removeIf(channel -> !preference.isChannelEnabled(channel));
		return channels;
	}

	private DeliveryTask taskFor(NotificationRequestEntity request, NotificationChannel channel, NotificationPreference preference) {
		NotificationPriority priority = request.getPriority() != null
				? request.getPriority()
				: typeRegistry.getPriority(request.getType());
		Instant wantedAt = request.getScheduledAt() != null ? request.getScheduledAt() : request.getRequestedAt();

		return new DeliveryTask(UUID.randomUUID(), request.getNotificationId(), request.getIdempotencyKey(),
				request.getUserId(), channel, request.getType(), priority, request.getEncryptedContext(), 0,
				clock.instant(), quietHoursPolicy.availableAt(priority, preference, wantedAt));
	}

	/** Ends a request that can never be sent. The row stays, because nothing else records why. */
	private void close(NotificationRequestEntity request, RequestStatus status, String reason) {
		request.setStatus(status);
		request.setFailureReason(reason);
		request.setUpdatedAt(clock.instant());
		log.warn("Notification {} will not be sent: {}", request.getNotificationId(), reason);
	}

	private void recordFailure(Attempt attempt, RuntimeException failure) {
		Instant now = clock.instant();
		int attemptsMade = attempt.attemptsBefore + 1;
		boolean tryAgain = retryPolicy.allowsAnotherAfter(attemptsMade);
		// Only the type of the exception: its message comes from host code and may hold personal data.
		String reason = failure.getClass().getSimpleName();

		Integer recorded = ownTransaction.execute(transaction -> requests.recordFailure(
				attempt.notificationId, attempt.attemptsBefore,
				tryAgain ? RequestStatus.PENDING : RequestStatus.FAILED, reason,
				tryAgain ? now.plus(retryPolicy.delayAfter(attemptsMade)) : now, now));
		if (recorded == null || recorded == 0) {
			log.info("Expanding notification {} failed here ({}), but another server has handled it since", attempt.notificationId, reason);
			return;
		}
		log.warn("Expanding notification {} failed on attempt {} ({}); {}", attempt.notificationId, attemptsMade,
				reason, tryAgain ? "it will be tried again" : "giving up");
	}

	/** Which request an attempt was for. Kept outside the transaction, so it survives the rollback. */
	private static final class Attempt {
		private UUID notificationId;
		private int attemptsBefore;

		private void startedFor(NotificationRequestEntity request) {
			notificationId = request.getNotificationId();
			attemptsBefore = request.getRetryCount();
		}
	}
}
