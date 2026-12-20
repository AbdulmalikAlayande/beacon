package io.github.abdulmalikalayande.beacon.core.entity;

/** Where a row of {@code notification_request} stands. A row that was expanded is deleted, so it needs no status. */
public enum RequestStatus {

	/** Waiting to be expanded, or to be tried again once its {@code available_at} has passed. */
	PENDING,

	/** Could not be expanded and will not be tried again. The row stays, because nothing else records the failure. */
	FAILED,

	/** Its idempotency key was already used for an earlier notification, so nothing is sent. */
	REJECTED
}
