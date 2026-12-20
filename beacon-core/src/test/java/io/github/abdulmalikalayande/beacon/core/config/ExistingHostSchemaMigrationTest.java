package io.github.abdulmalikalayande.beacon.core.config;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(locations = "classpath:application-test.properties")
@DisplayName("Beacon's migrations on a database that already holds the host's tables")
class ExistingHostSchemaMigrationTest {

	private static final String HOST_SCHEMA = "host_with_tables";

	@Autowired
	private Flyway flyway;
	@Autowired
	private JdbcTemplate jdbcTemplate;

	@BeforeEach
	void createHostSchema() {
		dropHostSchema();
		jdbcTemplate.execute("CREATE SCHEMA " + HOST_SCHEMA);
		jdbcTemplate.execute("CREATE TABLE " + HOST_SCHEMA + ".payments (id INT PRIMARY KEY)");
	}

	@AfterEach
	void dropHostSchema() {
		jdbcTemplate.execute("DROP SCHEMA IF EXISTS " + HOST_SCHEMA + " CASCADE");
	}

	@Test
	@DisplayName("every migration runs, V1 included, and the host's table is untouched")
	void everyMigrationRuns() {
		Flyway.configure().configuration(flyway.getConfiguration())
				.schemas(HOST_SCHEMA).defaultSchema(HOST_SCHEMA).load().migrate();

		List<String> tables = jdbcTemplate.queryForList(
				"SELECT table_name FROM information_schema.tables WHERE table_schema = ?", String.class, HOST_SCHEMA);
		assertThat(tables).contains("payments", "notification_queue", "notification_status",
				"deduplication_store", "notification_request");
	}
}
