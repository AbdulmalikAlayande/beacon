# 0010. `send()` writes a request row in the host's transaction (transactional outbox)

- Status: Accepted
- Date: 2026-11-02
- Register entries: D-065, D-053
- Document status: Approved, last checked against the code on 2026-11-02

## Context

Beacon promises that a notification exists if and only if the host's work committed. The current design (ADR 0029) keeps the first half of that promise: nothing is queued when the host rolls back. It breaks the second half. The queue rows are written by a listener after the host has committed, so if that listener fails (the database blips, or the application restarts at that moment), the host's work is saved but the notification is gone. Its idempotency key is already claimed, so a retry is rejected as a duplicate (register G-17).

Whatever replaces it must not let Beacon break the host's own transaction: a notification problem should never roll back a payment.

## Decision

- `send()` validates the request, claims the idempotency key (unchanged), then inserts **one request row** in the host's transaction and returns. There is no event and no after-commit listener.
- The key claim and the request row are written in **one** transaction. Inside a host transaction, both join it. Without one, `send()` opens its own for both, so a failed insert never leaves a claimed key with no request behind it.
- The request row commits if and only if the host's work commits.
- The request row stores:
  - notification ID, idempotency key, user ID, type;
  - priority as sent (it may be null);
  - preferred channels;
  - the encrypted context (ADR 0014);
  - `scheduledAt`;
  - `requestedAt`, the Clock's time inside `send()`.
- Quiet hours and `availableAt` are measured from `scheduledAt` if given, otherwise from `requestedAt`, never from the time of expansion.
- The request table is `notification_request` (migration V3). Its idempotency key is unique.
- The queue poller expands request rows into channel tasks (ADR 0018). Expansion does what the listener does today: resolve the user, resolve channels and priority, apply quiet hours, and fan out into channel tasks and status rows. It runs in one transaction with deleting the request row, and a failure is retried, not lost.
- The order of work in `send()` becomes: validate, claim the key, derive the notification ID (ADR 0011), insert the request row, return `NotificationResponse` with status `CREATED`. The response is an acknowledgement, not "queued", because channel tasks only exist after expansion.

## Consequences

- Nothing can be lost between the host's commit and Beacon's write, which closes G-17.
- Beacon does very little in the host's transaction: the key claim and one insert. A duplicate raises no database error (ADR 0015), and `send()` rejects values too long for their columns first. A real database failure at that point, such as a lost connection, still fails the host's transaction, as it would for the host's own statements.
- Inside a host transaction, a duplicate must not mark the transaction as rollback-only, or the host could not catch it and commit.
- A failing user lookup is retried during expansion instead of losing the notification.
- Beacon's tables must share the host's database and transaction. There is no separate datasource for Beacon.
- The event, the listener and their tests change. Most of `NotificationIngestionTransactionalTest` checks queue and status rows straight after commit; those rows now exist only after expansion, so the tests must run the expand step first or check the request table. `listenerWaitsForCommit_notForPublish` and `noTransaction_tasksAreQueuedImmediately` are tied to the listener and are rewritten.
- The rollback behaviour of the dedup stores does not change (ADR 0015): the JDBC store's claim rolls back with the host; the in-memory and Redis stores keep the key claimed.
- Decided 2026-12-20 (register D-141 to D-145):
  - a failing expansion gets 5 attempts in total, the first one included, with exponential backoff between them; then the request row is kept, marked failed;
  - an unknown user, or no channel overlap, is not retried; the request row is kept with that reason;
  - a key already in `notification_status`, on any channel, ends the request as rejected, never retried;
  - a successfully expanded request row is deleted in the same transaction.

## Alternatives rejected

- **Keep the after-commit listener** (option A, ADR 0029). A listener failure after the host commits loses the notification while its key stays claimed.
- **Run the listener before commit, inside the host's transaction** (option B1). The queue rows would commit with the host's work, but any failure in Beacon at that point, including a failure in the host's own `UserPreferenceResolver`, would roll back the host's business transaction because of a notification.

## In the code

The table (`V3__create_notification_request.sql`) and the expand step (`beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/expansion/RequestExpander.java`, tested by `RequestExpanderTest`) exist. `send()` does not write requests yet and nothing calls the expander, so the code still implements ADR 0029. This work is part of item 6: the request table, the `send()` change and the expand step come first, followed by claiming, stuck-row recovery and the poller.
