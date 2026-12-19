package io.github.abdulmalikalayande.beacon.core.listener;

import io.github.abdulmalikalayande.beacon.api.dto.NotificationPreference;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationPriority;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationType;
import io.github.abdulmalikalayande.beacon.api.port.NotificationQueue;
import io.github.abdulmalikalayande.beacon.api.spi.UserPreferenceResolver;
import io.github.abdulmalikalayande.beacon.core.crypto.ContextEncryptor;
import io.github.abdulmalikalayande.beacon.core.defaults.DefaultNotificationTypeRegistry;
import io.github.abdulmalikalayande.beacon.core.event.NotificationRequestedEvent;
import io.github.abdulmalikalayande.beacon.core.repository.NotificationStatusRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("NotificationRequestedEventListener")
class NotificationRequestedEventListenerTest {

	private final Clock clock = Clock.fixed(Instant.parse("2026-05-31T03:00:00Z"), ZoneId.of("Africa/Lagos"));
	private final NotificationQueue queue = mock(NotificationQueue.class);
	private final UserPreferenceResolver resolver = mock(UserPreferenceResolver.class);
	private final NotificationStatusRepository statuses = mock(NotificationStatusRepository.class);
	private final NotificationRequestedEventListener listener = new NotificationRequestedEventListener(
			clock, queue, resolver, new DefaultNotificationTypeRegistry(), statuses, mock(ContextEncryptor.class));

	@Test
	@DisplayName("a user whose enabled channels are null is treated as having none: nothing is queued, nothing fails")
	void nullEnabledChannels_queuesNothing_doesNotThrow() {
		when(resolver.resolve("user-1")).thenReturn(new NotificationPreference(
				"user-1", "ada@example.com", null, null, null, "Africa/Lagos", null, null));
		NotificationRequestedEvent event = new NotificationRequestedEvent(
				UUID.randomUUID(), "key-1", "user-1", null, NotificationType.SECURITY_ALERT,
				NotificationPriority.HIGH, List.of(NotificationChannel.EMAIL), Map.of());

		assertDoesNotThrow(() -> listener.onNotificationRequested(event));

		verify(resolver).resolve("user-1");
		verifyNoInteractions(queue, statuses);
	}
}
