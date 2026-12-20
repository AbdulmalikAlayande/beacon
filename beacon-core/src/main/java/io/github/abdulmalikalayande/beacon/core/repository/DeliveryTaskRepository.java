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
