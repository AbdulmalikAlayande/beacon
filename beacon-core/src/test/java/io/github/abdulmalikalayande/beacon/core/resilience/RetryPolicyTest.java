package io.github.abdulmalikalayande.beacon.core.resilience;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("RetryPolicy: 5 attempts in total, 30 seconds doubling up to 1 hour, with jitter")
class RetryPolicyTest {

	private static final Duration BASE = Duration.ofSeconds(30);
	private static final Duration MAX = Duration.ofHours(1);

	private final RetryPolicy withoutJitter = new RetryPolicy(5, BASE, MAX, () -> 0.0);

	@Test
	@DisplayName("the first attempt counts: after 4 there is one left, after 5 there is none")
	void fiveAttemptsInTotal() {
		assertThat(withoutJitter.allowsAnotherAfter(1)).isTrue();
		assertThat(withoutJitter.allowsAnotherAfter(4)).isTrue();
		assertThat(withoutJitter.allowsAnotherAfter(5)).isFalse();
		assertThat(withoutJitter.allowsAnotherAfter(6)).isFalse();
	}

	@Test
	@DisplayName("the delay doubles after every attempt")
	void delayDoubles() {
		assertThat(withoutJitter.delayAfter(1)).isEqualTo(Duration.ofSeconds(30));
		assertThat(withoutJitter.delayAfter(2)).isEqualTo(Duration.ofSeconds(60));
		assertThat(withoutJitter.delayAfter(3)).isEqualTo(Duration.ofSeconds(120));
		assertThat(withoutJitter.delayAfter(4)).isEqualTo(Duration.ofSeconds(240));
	}

	@Test
	@DisplayName("the delay never passes the maximum, however many attempts were made and whatever the jitter")
	void delayIsCapped() {
		RetryPolicy fullJitter = new RetryPolicy(1000, BASE, MAX, () -> 0.999);

		assertThat(new RetryPolicy(1000, BASE, MAX, () -> 0.0).delayAfter(8)).isEqualTo(MAX);
		assertThat(fullJitter.delayAfter(8)).isEqualTo(MAX);
		assertThat(fullJitter.delayAfter(500)).isEqualTo(MAX);
	}

	@Test
	@DisplayName("jitter adds up to a fifth, so failures from one outage do not all come back at once")
	void jitterAddsUpToAFifth() {
		assertThat(new RetryPolicy(5, BASE, MAX, () -> 0.5).delayAfter(1)).isEqualTo(Duration.ofSeconds(33));

		RetryPolicy defaults = new RetryPolicy();
		for (int i = 0; i < 100; i++) {
			assertThat(defaults.delayAfter(1)).isBetween(Duration.ofSeconds(30), Duration.ofSeconds(36));
		}
	}

	@Test
	@DisplayName("delays too long to calculate with are rejected at once, and the longest allowed one works")
	void extremeDelays() {
		Duration tooLong = Duration.ofSeconds(Long.MAX_VALUE / 1000 + 1);
		assertThatThrownBy(() -> new RetryPolicy(5, tooLong, tooLong, () -> 0.0)).isInstanceOf(IllegalArgumentException.class);

		Duration longest = Duration.ofMillis(Long.MAX_VALUE);
		assertThat(new RetryPolicy(5, longest.minusMillis(1), longest, () -> 0.999).delayAfter(2)).isEqualTo(longest);
	}

	@Test
	@DisplayName("settings that cannot work are rejected")
	void badSettingsAreRejected() {
		assertThatThrownBy(() -> new RetryPolicy(0, BASE, MAX, () -> 0.0)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new RetryPolicy(5, Duration.ZERO, MAX, () -> 0.0)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new RetryPolicy(5, MAX, BASE, () -> 0.0)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> withoutJitter.delayAfter(0)).isInstanceOf(IllegalArgumentException.class);
	}
}
