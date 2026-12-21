package io.github.abdulmalikalayande.beacon.api.port;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;

/**
 * The queue that holds delivery tasks between routing and delivery.
 *
 * <p><b>Library provides implementations; pluggable.</b> The default is a durable
 * database-backed queue requiring no extra infrastructure. Hosts can swap in
 * Kafka, RabbitMQ, or Pulsar implementations for higher throughput without
 * changing any other code.
 *
 * <p>With a queue of the host's own, tasks still wait in Beacon's database until they are due.
 * Beacon then calls {@link #enqueue}, and the host's message listener hands each task to the
 * {@link DeliveryHandler}.
 */
public interface NotificationQueue {

    /**
     * Enqueue a task. It becomes eligible for delivery at its {@code availableAt}, which
     * already accounts for scheduling and quiet hours. A host's own queue only gets tasks that
     * are due, so it never has to delay one.
     *
     * <p>Return only once the queue has safely taken the task, for a broker once it has confirmed
     * the message, and throw if it has not. Beacon forgets the task after this returns, so
     * returning early can lose it. The same task may be enqueued twice after a crash.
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