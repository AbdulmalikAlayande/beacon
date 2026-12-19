package io.github.abdulmalikalayande.beacon.core.dedup;

import io.github.abdulmalikalayande.beacon.api.exception.DuplicateNotificationException;
import io.github.abdulmalikalayande.beacon.api.exception.NotificationException;
import io.github.abdulmalikalayande.beacon.api.port.DeduplicationStore;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Objects;


public class JdbcDeduplicationStore implements DeduplicationStore {

	private final JdbcTemplate jdbcTemplate;
	public static final Logger logger = LoggerFactory.getLogger(JdbcDeduplicationStore.class);

	public JdbcDeduplicationStore(JdbcTemplate jdbcTemplate){
		this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "JdbcTemplate must not be null");
		if (jdbcTemplate.getDataSource() == null) {
			throw new IllegalArgumentException("JdbcTemplate must have a DataSource configured");
		}
	}
	
	@Override
	public boolean isSeen(String idempotencyKey) {
		if (StringUtils.isBlank(idempotencyKey))
			throw new IllegalArgumentException("idempotencyKey must not be null or blank");
		String sqlQuery = """
				SELECT EXISTS(SELECT 1 FROM deduplication_store WHERE idempotency_key = ?)
				""";
		Boolean queryResult = jdbcTemplate.queryForObject(sqlQuery, Boolean.class, idempotencyKey);
		return queryResult != null && queryResult;
	}
	
	@Override
	public void markSeen(String idempotencyKey) {
		if (StringUtils.isBlank(idempotencyKey)) {
			throw new IllegalArgumentException("idempotencyKey must not be null or blank");
		}
		// ON CONFLICT DO NOTHING, not a caught constraint violation: this runs inside the host's
		// transaction, and PostgreSQL aborts the whole transaction on any error. This way a duplicate
		// is 0 inserted rows, so the host can catch the exception and still commit its own work.
		String sqlQuery = """
			INSERT INTO deduplication_store (idempotency_key) VALUES (?)
			ON CONFLICT (idempotency_key) DO NOTHING
			""";
		int insertedRows;
		try {
			insertedRows = jdbcTemplate.update(sqlQuery, idempotencyKey);
		} catch (DataAccessException e) {
			logger.error("Failed to persist an idempotency key", e);
			throw new NotificationException(e.getMessage(), e);
		}
		if (insertedRows == 0) {
			logger.debug("Duplicate idempotency key rejected");
			throw new DuplicateNotificationException(idempotencyKey);
		}
	}
	
	@Override
	public boolean acquireDeliveryLock(String notificationId) {
		return false;
	}
	
	@Override
	public void releaseDeliveryLock(String notificationId) {
	
	}
}
