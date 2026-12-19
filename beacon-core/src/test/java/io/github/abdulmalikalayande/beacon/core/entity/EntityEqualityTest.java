package io.github.abdulmalikalayande.beacon.core.entity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

@DisplayName("Entity equality: by ID only, and safe before an ID exists")
class EntityEqualityTest {

	@Test
	@DisplayName("two status rows without an ID are different rows, and comparing them does not throw")
	void statusRowsWithoutIds_areNotEqual() {
		assertNotEquals(new NotificationStatusEntity(), new NotificationStatusEntity());
	}

	@Test
	@DisplayName("a status row without an ID is not equal to a saved one, in either direction")
	void statusRowWithoutId_isNotEqualToASavedOne() {
		NotificationStatusEntity unsaved = new NotificationStatusEntity();
		NotificationStatusEntity saved = statusWithId(UUID.randomUUID());

		assertNotEquals(unsaved, saved);
		assertNotEquals(saved, unsaved);
	}

	@Test
	@DisplayName("status rows with the same ID are equal and share a hash code; different IDs are not equal")
	void statusRows_areComparedById() {
		UUID id = UUID.randomUUID();

		assertEquals(statusWithId(id), statusWithId(id));
		assertEquals(statusWithId(id).hashCode(), statusWithId(id).hashCode());
		assertNotEquals(statusWithId(id), statusWithId(UUID.randomUUID()));
	}

	@Test
	@DisplayName("two delivery tasks without an ID are different tasks")
	void deliveryTasksWithoutIds_areNotEqual() {
		assertNotEquals(new DeliveryTaskEntity(), new DeliveryTaskEntity());
	}

	@Test
	@DisplayName("delivery tasks with the same ID are equal")
	void deliveryTasks_areComparedById() {
		UUID id = UUID.randomUUID();
		DeliveryTaskEntity first = new DeliveryTaskEntity();
		first.setId(id);
		DeliveryTaskEntity second = new DeliveryTaskEntity();
		second.setId(id);

		assertEquals(first, second);
		assertEquals(first.hashCode(), second.hashCode());
	}

	private static NotificationStatusEntity statusWithId(UUID id) {
		NotificationStatusEntity entity = new NotificationStatusEntity();
		entity.setId(id);
		return entity;
	}
}
