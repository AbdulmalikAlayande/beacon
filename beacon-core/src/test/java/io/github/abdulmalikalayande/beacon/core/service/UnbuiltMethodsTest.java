package io.github.abdulmalikalayande.beacon.core.service;

import io.github.abdulmalikalayande.beacon.api.port.DeduplicationStore;
import io.github.abdulmalikalayande.beacon.core.crypto.ContextEncryptor;
import io.github.abdulmalikalayande.beacon.core.queue.DatabaseNotificationQueue;
import io.github.abdulmalikalayande.beacon.core.repository.DeliveryTaskRepository;
import io.github.abdulmalikalayande.beacon.core.repository.NotificationRequestWriter;
import jakarta.validation.Validator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

@DisplayName("Methods that are not built yet fail clearly instead of pretending to work")
class UnbuiltMethodsTest {

	private final Clock clock = Clock.fixed(Instant.parse("2026-05-31T03:00:00Z"), ZoneOffset.UTC);
	private final NotificationServiceImplementation service = new NotificationServiceImplementation(
			clock, mock(Validator.class), mock(ContextEncryptor.class), mock(DeduplicationStore.class),
			mock(NotificationRequestWriter.class), mock(PlatformTransactionManager.class));

	@Test
	@DisplayName("sendBatch does not return null as if a batch had been accepted")
	void sendBatch_isUnsupported() {
		assertThrows(UnsupportedOperationException.class, () -> service.sendBatch(null));
	}

	@Test
	@DisplayName("getStatus does not return null, which means 'unknown notification'")
	void getStatus_isUnsupported() {
		assertThrows(UnsupportedOperationException.class, () -> service.getStatus("any-id"));
	}

	@Test
	@DisplayName("cancelScheduled does not let the host believe a notification was cancelled")
	void cancelScheduled_isUnsupported() {
		assertThrows(UnsupportedOperationException.class, () -> service.cancelScheduled("any-id"));
	}

	@Test
	@DisplayName("enqueueDead does not silently drop a failed task")
	void enqueueDead_isUnsupported() {
		DatabaseNotificationQueue queue = new DatabaseNotificationQueue(clock, mock(DeliveryTaskRepository.class),
				mock(PlatformTransactionManager.class));

		assertThrows(UnsupportedOperationException.class, () -> queue.enqueueDead(null, "any reason"));
	}
}
