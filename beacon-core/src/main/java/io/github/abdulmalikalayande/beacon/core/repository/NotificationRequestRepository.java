package io.github.abdulmalikalayande.beacon.core.repository;

import io.github.abdulmalikalayande.beacon.core.entity.NotificationRequestEntity;
import io.github.abdulmalikalayande.beacon.core.entity.RequestStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface NotificationRequestRepository extends JpaRepository<NotificationRequestEntity, UUID> {

	/**
	 * Locks the next request that is ready, skipping rows another server has locked. The lock lasts
	 * until the caller's transaction ends, so the caller must be in one.
	 */
	@Query(nativeQuery = true, value = """
			SELECT * FROM notification_request
			WHERE status = 'PENDING' AND available_at <= :now
			ORDER BY priority_rank, available_at
			LIMIT 1
			FOR UPDATE SKIP LOCKED
			""")
	Optional<NotificationRequestEntity> lockNextReady(@Param("now") Instant now);

	/**
	 * Records a failed attempt, unless the request has changed since that attempt read it
	 * (another server may have expanded it, or failed it too, in the meantime).
	 *
	 * @return 1 if the failure was recorded, 0 if the request had moved on
	 */
	@Modifying
	@Query("""
			UPDATE NotificationRequestEntity r
			SET r.retryCount = r.retryCount + 1, r.status = :status, r.failureReason = :reason,
			    r.availableAt = :availableAt, r.updatedAt = :now
			WHERE r.notificationId = :id AND r.retryCount = :attemptsBefore
			  AND r.status = io.github.abdulmalikalayande.beacon.core.entity.RequestStatus.PENDING
			""")
	int recordFailure(@Param("id") UUID id, @Param("attemptsBefore") int attemptsBefore,
					  @Param("status") RequestStatus status, @Param("reason") String reason,
					  @Param("availableAt") Instant availableAt, @Param("now") Instant now);
}
