package io.github.abdulmalikalayande.beacon.core.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Beacon's migrations stay out of the host's Flyway")
class MigrationLocationTest {

	private final PathMatchingResourcePatternResolver classpath = new PathMatchingResourcePatternResolver();

	@Test
	@DisplayName("nothing sits under db/migration: a host's Flyway scans it with all its subfolders, and two V1 files stop the host from starting")
	void nothingUnderTheHostsDefaultLocation() throws IOException {
		assertThat(classpath.getResources("classpath*:db/migration/**/*.sql")).isEmpty();
	}

	@Test
	@DisplayName("Beacon's migrations are in their own folder")
	void migrationsAreInBeaconsOwnFolder() throws IOException {
		assertThat(classpath.getResources("classpath*:db/beacon/V*.sql")).hasSizeGreaterThanOrEqualTo(3);
	}
}
