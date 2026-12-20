package io.github.abdulmalikalayande.beacon.core.entity;

import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationPriority;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationType;
import jakarta.persistence.*;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * One call to {@code send()}, waiting to be turned into one delivery task per channel.
 * The column {@code priority_rank} is computed by the database, so it is not mapped here.
 */
@Entity
@Table(name = "notification_request")
public class NotificationRequestEntity {

	@Id
	@Column(name = "notification_id", nullable = false)
	private UUID notificationId;

	@Column(name = "idempotency_key", nullable = false)
	private String idempotencyKey;

	@Column(name = "user_id", nullable = false)
	private String userId;

	@Enumerated(EnumType.STRING)
	@Column(name = "type", nullable = false)
	private NotificationType type;

	@Enumerated(EnumType.STRING)
	@Column(name = "priority")
	private NotificationPriority priority;

	@Convert(converter = ChannelListConverter.class)
	@Column(name = "preferred_channels")
	private List<NotificationChannel> preferredChannels;

	@Column(name = "encrypted_context")
	private String encryptedContext;

	@Column(name = "scheduled_at")
	private Instant scheduledAt;

	@Column(name = "requested_at", nullable = false, updatable = false)
	private Instant requestedAt;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false)
	private RequestStatus status;

	@Column(name = "retry_count", nullable = false)
	private int retryCount;

	@Column(name = "failure_reason")
	private String failureReason;

	@Column(name = "available_at", nullable = false)
	private Instant availableAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	public UUID getNotificationId() {
		return notificationId;
	}

	public void setNotificationId(UUID notificationId) {
		this.notificationId = notificationId;
	}

	public String getIdempotencyKey() {
		return idempotencyKey;
	}

	public void setIdempotencyKey(String idempotencyKey) {
		this.idempotencyKey = idempotencyKey;
	}

	public String getUserId() {
		return userId;
	}

	public void setUserId(String userId) {
		this.userId = userId;
	}

	public NotificationType getType() {
		return type;
	}

	public void setType(NotificationType type) {
		this.type = type;
	}

	public NotificationPriority getPriority() {
		return priority;
	}

	public void setPriority(NotificationPriority priority) {
		this.priority = priority;
	}

	public List<NotificationChannel> getPreferredChannels() {
		return preferredChannels;
	}

	public void setPreferredChannels(List<NotificationChannel> preferredChannels) {
		this.preferredChannels = preferredChannels;
	}

	public String getEncryptedContext() {
		return encryptedContext;
	}

	public void setEncryptedContext(String encryptedContext) {
		this.encryptedContext = encryptedContext;
	}

	public Instant getScheduledAt() {
		return scheduledAt;
	}

	public void setScheduledAt(Instant scheduledAt) {
		this.scheduledAt = scheduledAt;
	}

	public Instant getRequestedAt() {
		return requestedAt;
	}

	public void setRequestedAt(Instant requestedAt) {
		this.requestedAt = requestedAt;
	}

	public RequestStatus getStatus() {
		return status;
	}

	public void setStatus(RequestStatus status) {
		this.status = status;
	}

	public int getRetryCount() {
		return retryCount;
	}

	public void setRetryCount(int retryCount) {
		this.retryCount = retryCount;
	}

	public String getFailureReason() {
		return failureReason;
	}

	public void setFailureReason(String failureReason) {
		this.failureReason = failureReason;
	}

	public Instant getAvailableAt() {
		return availableAt;
	}

	public void setAvailableAt(Instant availableAt) {
		this.availableAt = availableAt;
	}

	public Instant getUpdatedAt() {
		return updatedAt;
	}

	public void setUpdatedAt(Instant updatedAt) {
		this.updatedAt = updatedAt;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (o == null || getClass() != o.getClass()) return false;
		NotificationRequestEntity that = (NotificationRequestEntity) o;
		return notificationId != null && notificationId.equals(that.notificationId);
	}

	@Override
	public int hashCode() {
		return Objects.hashCode(notificationId);
	}
}
