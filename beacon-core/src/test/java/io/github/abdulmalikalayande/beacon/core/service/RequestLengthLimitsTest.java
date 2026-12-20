package io.github.abdulmalikalayande.beacon.core.service;

import io.github.abdulmalikalayande.beacon.api.enums.NotificationType;
import io.github.abdulmalikalayande.beacon.api.request.NotificationRequest;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Values too long for Beacon's columns are rejected before they can break the host's transaction")
class RequestLengthLimitsTest {

	@Test
	@DisplayName("255 characters are accepted and 256 are not, for the key and the user ID")
	void keyAndUserId_areLimitedToTheirColumns() {
		assertThat(violations("k".repeat(255), "u".repeat(255))).isZero();
		assertThat(violations("k".repeat(256), "user")).isEqualTo(1);
		assertThat(violations("key", "u".repeat(256))).isEqualTo(1);
	}

	private static int violations(String key, String userId) {
		try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
			return factory.getValidator().validate(
					new NotificationRequest(key, userId, NotificationType.OTP, null, null, null, null)).size();
		}
	}
}
