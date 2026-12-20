package io.github.abdulmalikalayande.beacon.api.port;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;

/**
 * Where a queue hands its tasks back to Beacon for delivery.
 *
 * <p><b>Beacon implements this; a host's own queue calls it.</b> A host that puts a broker behind
 * {@link NotificationQueue} calls this from its message listener:
 * <ul>
 *   <li>If {@link #deliver} returns, Beacon is done with the message: acknowledge it. That does not
 *       mean the notification was sent. If it has to be tried again, Beacon has scheduled that itself.</li>
 *   <li>If it throws, do not acknowledge the message, so that the broker delivers it again.</li>
 * </ul>
 *
 * <p>It may be called from several threads at once.
 */
@FunctionalInterface
public interface DeliveryHandler {

    void deliver(DeliveryTask task);
}
