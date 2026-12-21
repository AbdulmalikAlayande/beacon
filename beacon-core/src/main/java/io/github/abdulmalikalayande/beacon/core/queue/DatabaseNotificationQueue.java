package io.github.abdulmalikalayande.beacon.core.queue;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationStatus;
import io.github.abdulmalikalayande.beacon.api.port.NotificationQueue;
import io.github.abdulmalikalayande.beacon.core.entity.DeliveryTaskEntity;
import io.github.abdulmalikalayande.beacon.core.repository.DeliveryTaskRepository;
import jakarta.validation.ConstraintViolationException;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * The default {@link NotificationQueue}: tasks wait as rows in {@code notification_queue}.
 *
 * <p>Claiming, refreshing and recovering are here and not on the port, because they only make sense
 * for a queue that is a table. A broker pushes its messages instead.
 */
public class DatabaseNotificationQueue implements NotificationQueue {
	
	private static final Logger log = LoggerFactory.getLogger(DatabaseNotificationQueue.class);
	
	private final Clock clock;
	private final DeliveryTaskRepository deliveryTaskRepository;
	private final TransactionTemplate ownTransaction;
	
	public DatabaseNotificationQueue(Clock clock, DeliveryTaskRepository deliveryTaskRepository,
									 PlatformTransactionManager transactionManager) {
		this.clock = clock;
		this.deliveryTaskRepository = deliveryTaskRepository;
		this.ownTransaction = new TransactionTemplate(transactionManager);
		this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}
	
	@Override
	public void enqueue(@NonNull DeliveryTask task) {
		if (task == null) {
			throw new ConstraintViolationException("must not be null", Collections.emptySet());
		}
		DeliveryTaskEntity entity = new DeliveryTaskEntity();
		entity.setId(task.taskId());
		entity.setType(task.type());
		entity.setUserId(task.userId());
		entity.setChannel(task.channel());
		entity.setUpdatedAt(clock.instant());
		entity.setPriority(task.priority());
		entity.setCreatedAt(task.createdAt());
		entity.setAvailableAt(task.availableAt());
		entity.setRetryCount(task.retryCount());
		entity.setStatus(NotificationStatus.QUEUED);
		entity.setIdempotencyKey(task.idempotencyKey());
		entity.setNotificationId(task.notificationId());
		entity.setEncryptedContext(task.encryptedContext());
		
		deliveryTaskRepository.save(entity);
	}
	
	/**
	 * Takes up to {@code batchSize} tasks of one channel that are ready, the most urgent first and then
	 * the oldest.
	 * Tasks another server is taking at this moment are skipped, not waited for.
	 *
	 * <p>The claim is committed before this method returns, so no transaction stays open while the
	 * tasks are delivered. From then on {@code PROCESSING} keeps other servers away from them.
	 *
	 * @return the claimed tasks in the order they should be delivered, empty when none is ready
	 */
	public List<ClaimedTask> claim(NotificationChannel channel, int batchSize) {
		if (batchSize < 1) {
			throw new IllegalArgumentException("batchSize must be at least 1");
		}
		return ownTransaction.execute(transaction -> {
			Instant now = clock.instant();
			List<DeliveryTaskEntity> ready = deliveryTaskRepository.lockReady(channel.name(), now, batchSize);
			if (ready.isEmpty()) {
				return List.of();
			}
			UUID claimId = UUID.randomUUID();
			deliveryTaskRepository.markClaimed(ready.stream().map(DeliveryTaskEntity::getId).toList(), claimId, now);
			return ready.stream().map(entity -> new ClaimedTask(claimId, toTask(entity))).toList();
		});
	}
	
	/**
	 * Checks that a task is still held by the claim it was taken under and, if so, restarts its stuck
	 * timeout. Call this just before each send.
	 *
	 * @return false if the task was recovered, taken by another server or finished; it must then not be sent
	 */
	public boolean refreshClaim(ClaimedTask claimed) {
		Integer refreshed = ownTransaction.execute(transaction ->
				deliveryTaskRepository.refreshClaim(claimed.task().taskId(), claimed.claimId(), clock.instant()));
		return refreshed != null && refreshed == 1;
	}
	
	/**
	 * Removes a task that needs nothing more, if it is still held by the claim it was taken under.
	 *
	 * @return false if the task was recovered or taken by another server in the meantime; it is left alone then
	 */
	public boolean finish(ClaimedTask claimed) {
		Integer removed = ownTransaction.execute(transaction ->
				deliveryTaskRepository.deleteClaimed(claimed.task().taskId(), claimed.claimId()));
		return removed != null && removed == 1;
	}

	/**
	 * Gives a task back to be tried again later, if it is still held by the claim it was taken under.
	 *
	 * @param countsAsAttempt whether this uses up one of the task's attempts
	 * @return false if the task was recovered or taken by another server in the meantime; it is left alone then
	 */
	public boolean putBack(ClaimedTask claimed, Instant availableAt, boolean countsAsAttempt) {
		Integer changed = ownTransaction.execute(transaction -> deliveryTaskRepository.releaseClaimed(
				claimed.task().taskId(), claimed.claimId(), availableAt, countsAsAttempt ? 1 : 0, clock.instant()));
		return changed != null && changed == 1;
	}

	/**
	 * Puts a task that came back from a broker in the database again, to be tried later. A broker can
	 * be so quick that the task's row has not been removed yet; the row is then reused, and whoever
	 * was about to remove it no longer can.
	 *
	 * @param countsAsAttempt whether this uses up one of the task's attempts
	 */
	public void enqueueAgain(DeliveryTask task, Instant availableAt, boolean countsAsAttempt) {
		ownTransaction.executeWithoutResult(transaction -> deliveryTaskRepository.saveAgain(task.taskId(), task.notificationId(),
				task.idempotencyKey(), task.userId(), task.channel().name(), task.type().name(), task.priority().name(),
				task.encryptedContext(), task.retryCount() + (countsAsAttempt ? 1 : 0), availableAt, task.createdAt(), clock.instant()));
	}

	/**
	 * Puts tasks back in the queue that have been {@code PROCESSING} for {@code timeout} or longer,
	 * because the server that took them has probably died. Each recovery counts as an attempt.
	 *
	 * <p>That server may only be slow. It then finds out through {@link #refreshClaim} that the task
	 * is no longer its own.
	 *
	 * @return how many tasks were put back
	 */
	public int recoverStuck(Duration timeout) {
		if (timeout.isZero() || timeout.isNegative()) {
			throw new IllegalArgumentException("timeout must be positive");
		}
		Instant now = clock.instant();
		Integer recovered = ownTransaction.execute(transaction ->
				deliveryTaskRepository.recoverClaimedBefore(now.minus(timeout), now));
		int count = recovered == null ? 0 : recovered;
		if (count > 0) {
			log.warn("Put {} stuck delivery tasks back in the queue", count);
		}
		return count;
	}
	
	private static DeliveryTask toTask(DeliveryTaskEntity entity) {
		return new DeliveryTask(entity.getId(), entity.getNotificationId(), entity.getIdempotencyKey(), entity.getUserId(),
				entity.getChannel(), entity.getType(), entity.getPriority(), entity.getEncryptedContext(),
				entity.getRetryCount(), entity.getCreatedAt(), entity.getAvailableAt());
	}
	
	@Override
	public void enqueueDead(DeliveryTask task, String reason) {
		throw new UnsupportedOperationException("Dead letters are not supported yet");
	}
}
