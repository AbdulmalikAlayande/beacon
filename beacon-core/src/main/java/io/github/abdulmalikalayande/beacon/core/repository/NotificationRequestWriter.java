package io.github.abdulmalikalayande.beacon.core.repository;

import io.github.abdulmalikalayande.beacon.api.exception.NotificationException;
import io.github.abdulmalikalayande.beacon.api.request.NotificationRequest;
import io.github.abdulmalikalayande.beacon.core.entity.ChannelListConverter;
import io.github.abdulmalikalayande.beacon.core.entity.RequestStatus;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;

/**
 * Writes requests inside the host's transaction.
 *
 * <p>This is plain SQL and not JPA on purpose. Beacon shares the host's persistence context, and a
 * write through it would first save the host's own unfinished changes, so their errors would come out
 * of {@code send()}.
 */
public class NotificationRequestWriter {

	private final JdbcTemplate jdbcTemplate;
	private final ChannelListConverter channels = new ChannelListConverter();

	public NotificationRequestWriter(JdbcTemplate jdbcTemplate) {
		this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
	}

	/**
	 * Saves a request, ready to be expanded at once.
	 *
	 * @return false if there already is a request with this key. That is not a database error, so the
	 *         transaction stays usable.
	 */
	public boolean insert(UUID notificationId, NotificationRequest request, String encryptedContext, Instant requestedAt) {
		OffsetDateTime now = requestedAt.atOffset(ZoneOffset.UTC);
		try {
			return jdbcTemplate.update("""
					INSERT INTO notification_request
					    (notification_id, idempotency_key, user_id, type, priority, preferred_channels,
					     encrypted_context, scheduled_at, requested_at, status, available_at, updated_at)
					VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
					ON CONFLICT DO NOTHING
					""",
					notificationId, request.idempotencyKey(), request.userId(), request.type().name(),
					request.priority() == null ? null : request.priority().name(),
					channels.convertToDatabaseColumn(request.preferredChannels()), encryptedContext,
					request.scheduledAt() == null ? null : request.scheduledAt().atOffset(ZoneOffset.UTC),
					now, RequestStatus.PENDING.name(), now, now) == 1;
		} catch (DataAccessException e) {
			throw new NotificationException("The notification request could not be saved", e);
		}
	}

	/** Takes back a request that was inserted in the current transaction. */
	public void delete(UUID notificationId) {
		jdbcTemplate.update("DELETE FROM notification_request WHERE notification_id = ?", notificationId);
	}

	/**
	 * Whether the current transaction can still be used. After any database error PostgreSQL refuses
	 * everything until the rollback, and even a commit then only rolls back, without an error.
	 */
	public boolean transactionIsUsable() {
		try {
			jdbcTemplate.queryForObject("SELECT 1", Integer.class);
			return true;
		} catch (DataAccessException e) {
			return false;
		}
	}
}
