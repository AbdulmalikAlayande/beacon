package io.github.abdulmalikalayande.beacon.api.port;

/**
 * Backs Beacon's duplicate-prevention guarantee: has this trigger been seen before?
 *
 * <p><b>Library provides implementations; pluggable.</b> The database-backed store relies on a
 * unique constraint. A Redis-backed store and an in-memory store are also available.
 * Implementations must claim a key in one atomic step.
 *
 * <p>Keeping two workers off the same task is the queue's job, not this one's.
 */
public interface DeduplicationStore {
    
    /**
     * @param idempotencyKey the host-supplied key
     * @return {@code true} if this key has already been seen
     */
    boolean isSeen(String idempotencyKey);

    /**
     * Record a key as seen so future submissions are recognized as duplicates.
     *
     * @param idempotencyKey the key to remember
     */
    void markSeen(String idempotencyKey);

}