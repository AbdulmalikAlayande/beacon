package io.github.abdulmalikalayande.beacon.api.enums;

/**
 * The queue backend Beacon uses to hold delivery tasks between routing and
 * delivery.
 *
 * <p>{@link #DATABASE} is the zero-infrastructure default and requires nothing
 * beyond the PostgreSQL database Beacon already uses. The others are opt-in.
 *
 * <p>Only {@link #DATABASE} is built so far. Choosing another one stops the
 * application at startup, unless the host registers its own
 * {@code NotificationQueue}, which is then used.
 */
public enum QueueType {
    
    /**
     * Default. Tasks wait in the {@code notification_queue} table, claimed
     * via {@code SELECT ... FOR UPDATE SKIP LOCKED}. Durable,
     * survives restarts, and works across horizontally scaled host instances
     * with no extra infrastructure.
     */
    DATABASE,
    
    /** RabbitMQ broker. Opt-in for higher throughput. Not built yet. */
    RABBITMQ,

    /** Apache Kafka. Opt-in for very high throughput. Not built yet. */
    KAFKA,

    /** Apache Pulsar. Opt-in alternative broker. Not built yet. */
    PULSAR,

    /**
     * In-process queue (non-durable). Tasks are lost on restart.
     * Intended for tests and local development ONLY — never for production,
     * as it violates the no-missed-sends guarantee. Not built yet.
     */
    IN_MEMORY
}