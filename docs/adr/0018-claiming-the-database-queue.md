# 0018. The database queue is claimed in short transactions with `SKIP LOCKED`, and stuck rows are recovered

- Status: Accepted
- Date: 2026-11-02
- Register entries: D-093, D-094, D-095, D-096, D-065 (the expand step)
- Document status: Approved, last checked against the code on 2026-11-02

## Context

Hosts run several instances of their application. Each instance polls Beacon's tables, and no two may take the same work. Delivering a task means calling a provider, which can be slow, so no database transaction may stay open while that happens. A server can also die after taking work, and a task must not stay stuck forever because of it. Brokers work differently: they push messages to consumers rather than letting consumers claim rows.

## Decision

- **Claiming belongs to the database queue, not the port.** `claim(batchSize)` and `recoverStuck(timeout)` are methods of `DatabaseNotificationQueue`, not of `NotificationQueue`. What every queue shares on the way out is a small handler interface ("here is a task to deliver"), which the queue poller calls and the worker implements. This document calls it "the delivery handler"; its name is chosen when it is built.
- **A claim is a short transaction.** In one short transaction:
  1. select up to N ready rows (`status = 'QUEUED' AND available_at <= :now`) with `FOR UPDATE SKIP LOCKED`;
  2. set them to `PROCESSING`, with a new `claim_id` and with `updated_at` from the Clock;
  3. commit;
  4. then hand them to the handler.

  `:now` comes from the Clock, never from the database's `now()`.
- **Stuck rows are recovered.** Rows that have been `PROCESSING` for longer than a timeout (judged by `updated_at` and the Clock) go back to `QUEUED` with `retry_count + 1` and no `claim_id`. An expired timeout does not prove the first worker has stopped, only that it is late; the claim ID below is what stops a late worker from acting.
- **A worker proves it still holds a task** before every send and every later write: the write applies only where the row is still `PROCESSING` with its own `claim_id`. If no row matches, it drops the task.
- **Each poller tick runs three steps, in this order, each in its own short transaction:**
  1. recover stuck rows;
  2. expand request rows (ADR 0010): each request is locked with `FOR UPDATE SKIP LOCKED`, expanded into channel tasks and status rows, and deleted in **one** transaction, so the lock is held until the expansion commits and no other server can expand the same request; a failed expansion is retried;
  3. claim tasks and hand each one to the delivery handler.
- **The queue poller never dies.** One task failing does not stop the others, and no exception escapes the tick. The poller can be stopped, and claims nothing once stopped.
- In prose the component is called the "queue poller". Its class name is decided when it is built.

## Consequences

- Several application instances can poll at once without waiting for each other or claiming the same row.
- Delivery is **at least once**. Beacon prevents duplicate requests and keeps two workers off one task, but it cannot rule out a second send after a crash at the wrong moment (below). Providers are not required to be idempotent.
- No transaction stays open during a slow provider call; the `PROCESSING` status keeps a row claimed after its lock is released.
- A server that dies after claiming leaves its tasks `PROCESSING` only until the timeout. Counting each recovery in `retry_count` lets the retry limit (item 9) stop a task that crashes the server every time.
- Because expansion runs before claiming, a request expanded in a tick can be claimed in the same tick, so an OTP is not delayed by an extra poll interval. A busy tick spends time expanding before it delivers anything; that is acceptable at Beacon's scale, and the batch size limits it.
- A broker-based queue needs no claim or recovery code; it only calls the same delivery handler.
- Decided 2026-12-20 (register D-144, D-146, D-147):
  - claim order is priority, then oldest first, using a numeric `priority_rank` column with a matching partial index; LOW can wait while higher priorities fill the queue;
  - batch size 50, a tick every 2 seconds, stuck at 5 minutes or more, all configurable, run by a stoppable Spring `TaskScheduler`;
  - every claim writes a new random `claim_id`; just before each send the worker refreshes `updated_at` where the row is still `PROCESSING` with its own `claim_id`, and sends only if a row matched. The refresh restarts the stuck timeout, so a task that waited in its batch is not recovered during a short provider call;
  - provider calls time out well before the stuck timeout, so a task is not recovered while it is being sent;
  - a crash between the provider accepting a message and Beacon recording it can still cause a second send.

## Alternatives rejected

- **Claiming on the `NotificationQueue` port.** Rejected because claiming is a database idea; brokers push messages instead.
- **Holding the row lock until delivery finishes.** Rejected because a transaction would stay open during a slow provider call.
- **Letting an exception escape the poller's tick.** Rejected because, in Java, an exception that escapes a scheduled task cancels that schedule silently and permanently.
- **A Redis `SETNX` lock per notification as the worker's guard.** Superseded by this decision, because `SKIP LOCKED`, the `PROCESSING` status and the claim ID do that job without extra infrastructure (ADR 0026).

## In the code

- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/queue/DatabaseNotificationQueue.java`: `claim`, `refreshClaim` and `recoverStuck`. A claimed task is returned as `ClaimedTask`, which keeps the claim ID out of the public `DeliveryTask`.
- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/repository/DeliveryTaskRepository.java` (the queries)
- The claim and recovery indexes in `beacon-core/src/main/resources/db/beacon/V3__create_notification_request.sql`.
- Tests: `DatabaseNotificationQueueTest`.
- Not built yet: the queue poller (8 stubs in `beacon-core/src/test/java/io/github/abdulmalikalayande/beacon/core/queue/OutboxPollerTest.java`), and the retry limit that stops a task which is recovered again and again (item 9).
