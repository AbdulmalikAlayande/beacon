package io.github.abdulmalikalayande.beacon.api.service;

import io.github.abdulmalikalayande.beacon.api.dto.NotificationStatusRecord;
import io.github.abdulmalikalayande.beacon.api.request.BatchNotificationRequest;
import io.github.abdulmalikalayande.beacon.api.request.NotificationRequest;
import io.github.abdulmalikalayande.beacon.api.response.NotificationResponse;
import jakarta.validation.constraints.NotNull;

/**
 * The primary entry point hosts use to send notifications. This is the one
 * interface most host applications will interact with directly.
 *
 * <p><b>Transactions:</b> {@code send} saves the request in the caller's own
 * transaction. If that commits, the notification is accepted for good, even if
 * the application stops right afterwards. If it rolls back, there is no
 * notification. Without a transaction, the request is saved at once.
 *
 * <p>A {@code DuplicateNotificationException} can be caught, and the transaction
 * can still be committed. After a database error it cannot: the commit then fails.
 * {@code send} does not work in a read-only transaction.
 *
 * <p><b>Idempotency:</b> each request carries a host-supplied key. Submitting the
 * same key twice results in the duplicate being rejected, not delivered twice.
 * Never reuse a key for another event.
 *
 * <p>Implemented by beacon-core. Hosts never implement this.
 */
public interface NotificationService {

    /**
     * Accept a single-user notification for delivery.
     *
     * @param request the notification to send
     * @return an acknowledgement carrying the assigned notification id and
     *         early-lifecycle status
     * @throws io.github.abdulmalikalayande.beacon.api.exception.DuplicateNotificationException
     *         if the idempotency key has already been seen
     * @throws jakarta.validation.ConstraintViolationException
     *         if the request fails validation
     */
    NotificationResponse send(@NotNull NotificationRequest request);

    /**
     * Accept a batch notification targeting many users. <b>Not supported yet.</b>
     *
     * <p>Recipients are resolved according to the request's audience. For large
     * audiences, Beacon pages through users in chunks rather than loading them
     * all at once.
     *
     * @param request the batch to send
     * @return an acknowledgement for the accepted batch
     * @throws jakarta.validation.ConstraintViolationException
     *         if the request fails validation
     * @throws UnsupportedOperationException until this is built
     */
    NotificationResponse sendBatch(BatchNotificationRequest request);

    /**
     * Look up the current tracking record for a notification. <b>Not supported yet.</b>
     *
     * @param notificationId the id returned at acceptance time
     * @return the current status record, or {@code null} if unknown
     * @throws UnsupportedOperationException until this is built
     */
    NotificationStatusRecord getStatus(String notificationId);

    /**
     * <b>Not supported yet.</b> Cancel a notification that was scheduled for future delivery and has not
     * yet been dispatched. No-op if it has already been sent or does not exist.
     *
     * @param notificationId the id of the scheduled notification
     * @throws UnsupportedOperationException until this is built
     */
    void cancelScheduled(String notificationId);
}