# 0010. `send()` writes a request row in the host's transaction (transactional outbox)

- Status: Accepted
- Date: 2026-11-02
- Register entries: D-065, D-053
- Document status: Approved, last checked against the code on 2026-11-02

## Context

Beacon promises that a notification exists if and only if the host's work committed. The first design (ADR 0029) kept the first half of that promise: nothing was queued when the host rolled back. It broke the second half. The queue rows were written by a listener after the host had committed, so if that listener failed (the database blips, or the application restarts at that moment), the host's work is saved but the notification is gone. Its idempotency key is already claimed, so a retry is rejected as a duplicate (register G-17).

Whatever replaces it must not let Beacon break the host's own transaction: a notification problem should never roll back a payment.

## Decision

- `send()` validates the request, inserts **one request row** in the host's transaction, claims the idempotency key, and returns. There is no event and no after-commit listener.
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
- The queue poller expands request rows into channel tasks (ADR 0018). Expansion does the work: resolve the user, resolve channels and priority, apply quiet hours, and fan out into channel tasks and status rows. It runs in one transaction with deleting the request row, and a failure is retried, not lost.
- The order of work in `send()` is: validate, encrypt the context, insert the request row, claim the key, return `NotificationResponse` with status `CREATED`. The response is an acknowledgement, not "queued", because channel tasks only exist after expansion.
- **Save first, claim second** (changed 2026-12-20; the first version claimed first). A store outside the database, such as Redis, cannot release a key again. With the other order, a failed save would use up the key and the host could not try again. If the claim then says the key was already used, the row is taken back out.

## Consequences

- Nothing can be lost between the host's commit and Beacon's write, which closes G-17.
- Beacon does very little in the host's transaction: the key claim and one insert. A duplicate raises no database error (ADR 0015), and `send()` rejects values too long for their columns first. A real database failure at that point, such as a lost connection, still fails the host's transaction, as it would for the host's own statements.
- **A duplicate, or a failure outside the database such as Redis being down, does not cost the host its work.** Spring's transaction template marks the host's whole transaction for rollback when an exception passes through it, so `send()` carries the exception out and throws it afterwards.
- **A database error makes the host's commit fail, even if the host swallows the exception.** PostgreSQL has then already given up on the transaction, and its commit would roll back **without any error**: the host would believe its work was saved. After any failure, `send()` checks whether the transaction still works, and marks it for rollback if it does not.
- The request row is written with plain SQL, not through JPA. Beacon shares the host's persistence context, and a write through it would first save the host's own unfinished changes inside `send()`.
- If the host's transaction belongs to another database, Beacon cannot join it. The notification is then saved on its own, and a warning is logged once.
- Limits for hosts: `send()` does not work in a read-only transaction. A second `send()` with a key whose first transaction is still open waits for that one to end. Two transactions that send the same keys in opposite order can deadlock, and PostgreSQL then fails one of them.
- A failing user lookup is retried during expansion instead of losing the notification.
- Beacon's tables must share the host's database and transaction. There is no separate datasource for Beacon.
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

- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/service/NotificationServiceImplementation.java` (`send`)
- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/repository/NotificationRequestWriter.java` (the insert, and the check that the transaction still works)
- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/expansion/RequestExpander.java`
- `beacon-core/src/main/resources/db/beacon/V3__create_notification_request.sql`
- Tests: `SendTransactionTest`, `RequestExpanderTest`, `NotificationServiceImplementationTest`.
