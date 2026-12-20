package io.github.abdulmalikalayande.beacon.core.config;

import io.github.abdulmalikalayande.beacon.api.enums.QueueType;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The {@code beacon.queue.*} properties.
 *
 * @param type the queue to use. A {@code NotificationQueue} bean of the host's own is used whatever this says
 */
@ConfigurationProperties("beacon.queue")
public record BeaconQueueProperties(@DefaultValue("DATABASE") QueueType type) {
}
