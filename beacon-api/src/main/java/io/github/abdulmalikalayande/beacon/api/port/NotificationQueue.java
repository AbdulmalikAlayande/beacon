package io.github.abdulmalikalayande.beacon.api.port;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;

/**
 * The queue that holds delivery tasks between routing and delivery.
 *
 * <p><b>Library provides implementations; pluggable.</b> The default is a durable
 * database-backed queue requiring no extra infrastructure. Hosts can swap in
 * Kafka, RabbitMQ, or Pulsar implementations for higher throughput without
 * changing any other code.
 */
public interface NotificationQueue {

    /**
     * Enqueue a task. It becomes eligible for delivery at its {@code availableAt}, which
     * already accounts for scheduling and quiet hours.
     *
     * @param task the delivery task, never {@code null}
     */
    void enqueue(DeliveryTask task);

    /**
     * Move a task to the dead letter queue after all retries and fallbacks are
     * exhausted. The task's context remains encrypted at rest.
     *
     * @param task   the failed delivery task
     * @param reason a masked, PII-free description of why it failed
     */
    void enqueueDead(DeliveryTask task, String reason);
}