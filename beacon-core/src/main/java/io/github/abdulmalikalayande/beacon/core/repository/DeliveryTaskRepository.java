package io.github.abdulmalikalayande.beacon.core.repository;

import io.github.abdulmalikalayande.beacon.core.entity.DeliveryTaskEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** All of these need a transaction, which {@code DatabaseNotificationQueue} opens. */
public interface DeliveryTaskRepository extends JpaRepository<DeliveryTaskEntity, UUID> {

	/** Locks the next tasks of one channel that are ready, skipping rows another server has locked. */
	@Query(nativeQuery = true, value = """
			SELECT * FROM notification_queue
			WHERE status = 'QUEUED' AND channel = :channel AND available_at <= :now
			ORDER BY priority_rank, available_at
			LIMIT :batchSize
			FOR UPDATE SKIP LOCKED
			""")
	List<DeliveryTaskEntity> lockReady(@Param("channel") String channel, @Param("now") Instant now, @Param("batchSize") int batchSize);

	@Modifying
	@Query("""
			UPDATE DeliveryTaskEntity t
			SET t.status = io.github.abdulmalikalayande.beacon.api.enums.NotificationStatus.PROCESSING,
			    t.claimId = :claimId, t.updatedAt = :now
			WHERE t.id IN :ids
			""")
	int markClaimed(@Param("ids") List<UUID> ids, @Param("claimId") UUID claimId, @Param("now") Instant now);

	/** @return 1 if the task is still held by this claim, otherwise 0 */
	@Modifying
	@Query("""
			UPDATE DeliveryTaskEntity t
			SET t.updatedAt = :now
			WHERE t.id = :id AND t.claimId = :claimId
			  AND t.status = io.github.abdulmalikalayande.beacon.api.enums.NotificationStatus.PROCESSING
			""")
	int refreshClaim(@Param("id") UUID id, @Param("claimId") UUID claimId, @Param("now") Instant now);

	/** @return 1 if the task was still held by this claim and is now gone, otherwise 0 */
	@Modifying
	@Query("""
			DELETE FROM DeliveryTaskEntity t
			WHERE t.id = :id AND t.claimId = :claimId
			  AND t.status = io.github.abdulmalikalayande.beacon.api.enums.NotificationStatus.PROCESSING
			""")
	int deleteClaimed(@Param("id") UUID id, @Param("claimId") UUID claimId);

	/** @return 1 if the task was still held by this claim and is now waiting again, otherwise 0 */
	@Modifying
	@Query("""
			UPDATE DeliveryTaskEntity t
			SET t.status = io.github.abdulmalikalayande.beacon.api.enums.NotificationStatus.QUEUED,
			    t.claimId = NULL, t.availableAt = :availableAt, t.retryCount = t.retryCount + :attempts, t.updatedAt = :now
			WHERE t.id = :id AND t.claimId = :claimId
			  AND t.status = io.github.abdulmalikalayande.beacon.api.enums.NotificationStatus.PROCESSING
			""")
	int releaseClaimed(@Param("id") UUID id, @Param("claimId") UUID claimId, @Param("availableAt") Instant availableAt,
					   @Param("attempts") int attempts, @Param("now") Instant now);

	/** Saves a waiting task, whether or not its row still exists. One statement, so nothing can come between. */
	@Modifying
	@Query(nativeQuery = true, value = """
			INSERT INTO notification_queue (id, notification_id, idempotency_key, user_id, channel, type, priority,
			    encrypted_context, status, retry_count, available_at, created_at, updated_at)
			VALUES (:id, :notificationId, :key, :userId, :channel, :type, :priority,
			    :context, 'QUEUED', :retryCount, :availableAt, :createdAt, :now)
			ON CONFLICT (id) DO UPDATE
			SET status = 'QUEUED', claim_id = NULL, retry_count = EXCLUDED.retry_count,
			    available_at = EXCLUDED.available_at, updated_at = EXCLUDED.updated_at
			""")
	void saveAgain(@Param("id") UUID id, @Param("notificationId") UUID notificationId, @Param("key") String key,
				   @Param("userId") String userId, @Param("channel") String channel, @Param("type") String type,
				   @Param("priority") String priority, @Param("context") String context, @Param("retryCount") int retryCount,
				   @Param("availableAt") Instant availableAt, @Param("createdAt") Instant createdAt, @Param("now") Instant now);

	/** Puts back every task whose claim was last refreshed at {@code cutoff} or earlier. */
	@Modifying
	@Query("""
			UPDATE DeliveryTaskEntity t
			SET t.status = io.github.abdulmalikalayande.beacon.api.enums.NotificationStatus.QUEUED,
			    t.claimId = NULL, t.retryCount = t.retryCount + 1, t.updatedAt = :now
			WHERE t.status = io.github.abdulmalikalayande.beacon.api.enums.NotificationStatus.PROCESSING
			  AND t.updatedAt <= :cutoff
			""")
	int recoverClaimedBefore(@Param("cutoff") Instant cutoff, @Param("now") Instant now);
}
