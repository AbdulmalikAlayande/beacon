package io.github.abdulmalikalayande.beacon.core.repository;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@TestPropertySource(locations = "classpath:application-test.properties")
@DisplayName("V3 migration: request table, priority order and provider message ID")
class RequestTableMigrationTest {

	private static final Timestamp NOW = Timestamp.from(Instant.parse("2026-05-31T03:00:00Z"));

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Test
	@DisplayName("a request needs only what the host must give: priority, channels, context and schedule may be missing")
	void request_withoutOptionalValues_isStored() {
		assertThat(insertRequest(UUID.randomUUID(), "key-1", null)).isEqualTo(1);
	}

	@Test
	@DisplayName("a second request with the same key is skipped without an error, so the transaction stays usable")
	void sameKey_isSkippedWithoutAnError() {
		insertRequest(UUID.randomUUID(), "key-1", "HIGH");

		assertThat(insertRequest(UUID.randomUUID(), "key-1", "HIGH")).isZero();
		assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM notification_request", Integer.class)).isEqualTo(1);
	}

	@Test
	@DisplayName("tasks sort HIGH, MEDIUM, LOW by rank, not alphabetically")
	void tasks_sortByPriorityRank() {
		insertTask("LOW");
		insertTask("HIGH");
		insertTask("MEDIUM");

		List<String> order = jdbcTemplate.queryForList(
				"SELECT priority FROM notification_queue ORDER BY priority_rank", String.class);

		assertThat(order).containsExactly("HIGH", "MEDIUM", "LOW");
	}

	@Test
	@DisplayName("requests sort the same way, and one without a priority sorts with MEDIUM")
	void requests_sortByPriorityRank_missingPriorityCountsAsMedium() {
		insertRequest(UUID.randomUUID(), "low", "LOW");
		insertRequest(UUID.randomUUID(), "none", null);
		insertRequest(UUID.randomUUID(), "high", "HIGH");

		List<String> order = jdbcTemplate.queryForList(
				"SELECT idempotency_key FROM notification_request ORDER BY priority_rank", String.class);

		assertThat(order).containsExactly("high", "none", "low");
	}

	@Test
	@DisplayName("a status row can hold the provider's message ID, and does not need one")
	void statusRow_hasAnOptionalProviderMessageId() {
		String nullable = jdbcTemplate.queryForObject("""
				SELECT is_nullable FROM information_schema.columns
				WHERE table_name = 'notification_status' AND column_name = 'provider_message_id'
				""", String.class);

		assertThat(nullable).isEqualTo("YES");
	}

	@Test
	@DisplayName("after a task is recovered and claimed again, the first worker can no longer touch it")
	void staleClaim_matchesNoRow() {
		insertTask("HIGH");
		UUID firstClaim = UUID.randomUUID();
		UUID secondClaim = UUID.randomUUID();
		jdbcTemplate.update("UPDATE notification_queue SET status = 'PROCESSING', claim_id = ?", firstClaim);
		jdbcTemplate.update("UPDATE notification_queue SET status = 'QUEUED', claim_id = NULL");
		jdbcTemplate.update("UPDATE notification_queue SET status = 'PROCESSING', claim_id = ?", secondClaim);

		String refresh = "UPDATE notification_queue SET updated_at = ? WHERE status = 'PROCESSING' AND claim_id = ?";

		assertThat(jdbcTemplate.update(refresh, NOW, firstClaim)).isZero();
		assertThat(jdbcTemplate.update(refresh, NOW, secondClaim)).isEqualTo(1);
	}

	@Test
	@DisplayName("the poller's queries have their indexes, and the old poll index is gone")
	void indexes_matchThePollerQueries() {
		List<String> indexes = jdbcTemplate.queryForList("""
				SELECT indexname FROM pg_indexes
				WHERE tablename IN ('notification_request', 'notification_queue', 'notification_status')
				""", String.class);

		assertThat(indexes)
				.contains("idx_notification_request_pending", "idx_notification_queue_claim_by_channel",
						"idx_notification_queue_stuck", "idx_notification_status_provider_message")
				.doesNotContain("idx_notification_queue_poll", "idx_notification_queue_claim");
	}

	private int insertRequest(UUID notificationId, String key, String priority) {
		return jdbcTemplate.update("""
				INSERT INTO notification_request
				    (notification_id, idempotency_key, user_id, type, priority, status, requested_at, available_at, updated_at)
				VALUES (?, ?, 'user-1', 'OTP', ?, 'PENDING', ?, ?, ?)
				ON CONFLICT (idempotency_key) DO NOTHING
				""", notificationId, key, priority, NOW, NOW, NOW);
	}

	private void insertTask(String priority) {
		jdbcTemplate.update("""
				INSERT INTO notification_queue
				    (id, notification_id, idempotency_key, user_id, channel, type, priority, status,
				     available_at, created_at, updated_at)
				VALUES (?, ?, ?, 'user-1', 'SMS', 'OTP', ?, 'QUEUED', ?, ?, ?)
				""", UUID.randomUUID(), UUID.randomUUID(), priority, priority, NOW, NOW, NOW);
	}
}
