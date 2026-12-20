# 0018. The database queue is claimed in short transactions with `SKIP LOCKED`, and stuck rows are recovered

- Status: Accepted
- Date: 2026-11-02
- Register entries: D-093, D-094, D-095, D-096, D-065 (the expand step)
- Document status: Approved, last checked against the code on 2026-11-02

## Context

Hosts run several instances of their application. Each instance polls Beacon's tables, and no two may take the same work. Delivering a task means calling a provider, which can be slow, so no database transaction may stay open while that happens. A server can also die after taking work, and a task must not stay stuck forever because of it. Brokers work differently: they push messages to consumers rather than letting consumers claim rows.

## Decision

- **Claiming belongs to the database queue, not the port.** `claim(batchSize)` and `recoverStuck(timeout)` are methods of `DatabaseNotificationQueue`, not of `NotificationQueue`. What every queue shares on the way out is the worker (`DeliveryWorker`). The queue poller calls it directly; a host's own queue reaches it through the public `DeliveryHandler`.
- **The worker returns what should happen next, and never touches the row.** `DeliveryResult` says finished, or try again at a given time and whether that counts as an attempt. Whoever holds the claim acts on it: the poller removes the row or puts it back, only where the claim is still its own. If the worker throws, nobody knows how far it got, so the task is left to the stuck timeout.
- **A claim is a short transaction.** In one short transaction:
  1. select up to N ready rows of one channel (`status = 'QUEUED' AND channel = :channel AND available_at <= :now`) with `FOR UPDATE SKIP LOCKED`;
  2. set them to `PROCESSING`, with a new `claim_id` and with `updated_at` from the Clock;
  3. commit;
  4. then hand them to the handler.

  `:now` comes from the Clock, never from the database's `now()`.
- **Stuck rows are recovered.** Rows that have been `PROCESSING` for longer than a timeout (judged by `updated_at` and the Clock) go back to `QUEUED` with `retry_count + 1` and no `claim_id`. An expired timeout does not prove the first worker has stopped, only that it is late; the claim ID below is what stops a late worker from acting.
- **A task is only acted on by whoever still holds it.** Just before a task is delivered, and for every later write to it, the change applies only where the row is still `PROCESSING` with the same `claim_id`. If no row matches, the task is dropped.
- **Each poller tick runs three steps, in this order, each in its own short transaction:**
  1. recover stuck rows;
  2. expand request rows (ADR 0010): each request is locked with `FOR UPDATE SKIP LOCKED`, expanded into channel tasks and status rows, and deleted in **one** transaction, so the lock is held until the expansion commits and no other server can expand the same request; a failed expansion is retried;
  3. claim tasks and hand each one to the delivery handler.
- **The queue poller never dies.** One task failing does not stop the others, and no exception escapes the tick. The poller can be stopped, and claims nothing once stopped.
- In prose the component is called the "queue poller". Its class is `QueuePoller`.

## Consequences

- Several application instances can poll at once without waiting for each other or claiming the same row.
- Delivery is **at least once**. Beacon prevents duplicate requests and keeps two workers off one task, but it cannot rule out a second send after a crash at the wrong moment (below). Providers are not required to be idempotent.
- No transaction stays open during a slow provider call; the `PROCESSING` status keeps a row claimed after its lock is released.
- A server that dies after claiming leaves its tasks `PROCESSING` only until the timeout. Counting each recovery in `retry_count` lets the retry limit (item 9) stop a task that crashes the server every time.
- Because expansion runs before claiming, a request expanded in a tick can be claimed in the same tick, so an OTP is not delayed by an extra poll interval. A busy tick spends time expanding before it delivers anything; the batch size and the time a round waits for it limit that.
- A broker-based queue needs no claim or recovery code; it only calls `DeliveryHandler`.
- Decided 2026-12-20 (register D-144, D-146, D-147):
  - claim order is priority, then oldest first, using a numeric `priority_rank` column with a matching partial index; LOW can wait while higher priorities fill the queue;
  - a round every 2 seconds when idle and 0.1 seconds after the previous one while there is work, at most 50 requests expanded per round, stuck at 5 minutes or more, all configurable;
  - **every channel has delivery threads of its own** (3 each unless set otherwise) and its tasks are claimed separately, so a provider that hangs holds up only its own channel (register D-159). The original specification asks for this in section 5.5; the first version of the poller shared 5 threads between all channels and broke it;
  - **expanding has a thread of its own.** It asks the host for the user, which can hang. A round waits for it at most 2 seconds (configurable) and then claims and delivers without it. One server still expands one request at a time, so a lookup that hangs does hold up the new requests on that server;
  - a delivery that outlives a stop still counts towards its channel's limit after a restart;
  - **only as many tasks are claimed as can start at once**. Claiming a full batch and delivering it one by one would make an urgent task wait behind the batch, and tasks would pass their stuck timeout while still waiting, which uses up attempts without trying;
  - the poller has its own threads and does not publish them as beans: a scheduler bean makes Spring Boot leave out the host's own, and sharing the host's would let its jobs hold up Beacon;
  - stopping claims nothing more, then waits up to 20 seconds for running deliveries without interrupting them;
  - every claim writes a new random `claim_id`; just before handing a task over, the poller refreshes `updated_at` where the row is still `PROCESSING` with that `claim_id`, and delivers only if a row matched. The refresh restarts the stuck timeout;
  - one whole delivery, a second provider included, must finish well before the stuck timeout, so a task is not recovered while it is being sent (to be enforced with the worker, item 8);
  - a crash between the provider accepting a message and Beacon recording it can still cause a second send.

## Alternatives rejected

- **Claiming on the `NotificationQueue` port.** Rejected because claiming is a database idea; brokers push messages instead.
- **Holding the row lock until delivery finishes.** Rejected because a transaction would stay open during a slow provider call.
- **Letting an exception escape the poller's tick.** Rejected because, in Java, an exception that escapes a scheduled task cancels that schedule silently and permanently.
- **A Redis `SETNX` lock per notification as the worker's guard.** Superseded by this decision, because `SKIP LOCKED`, the `PROCESSING` status and the claim ID do that job without extra infrastructure (ADR 0026).

## In the code

- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/queue/DatabaseNotificationQueue.java`: `claim`, `refreshClaim` and `recoverStuck`. A claimed task is returned as `ClaimedTask`, which keeps the claim ID out of the public `DeliveryTask`.
- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/repository/DeliveryTaskRepository.java` (the queries)
- The claim and recovery indexes in `beacon-core/src/main/resources/db/beacon/V3__create_notification_request.sql` and `V4__claim_tasks_by_channel.sql`.
- Tests: `DatabaseNotificationQueueTest`.
- `QueuePoller` and `PollerSettings` in `beacon-core/.../core/poller`, `DeliveryWorker` and `DeliveryResult` in `core/delivery`, and `QueueForwarder`, `BrokerDeliveryHandler` and `QueueSelection` in `core/queue`. Tests: `QueuePollerTest`, `QueuePollerIntegrationTest`, `BrokerDeliveryTest`, `BeaconQueueConfigTest`.
- No bean starts the poller yet: there is no worker to deliver anything.
- Not built yet: the retry limit that stops a task which is recovered again and again (item 9).
