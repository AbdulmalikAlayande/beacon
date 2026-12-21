# 0017. `DeliveryTask` is the queue contract; only `DatabaseNotificationQueue` sees the entity

- Status: Accepted
- Date: 2026-11-02
- Register entries: D-090, D-091, D-092
- Document status: Approved, last checked against the code on 2026-11-02

## Context

The default queue is a database table, but a host may replace it with Kafka, RabbitMQ or Pulsar. A Kafka message has no table row, so the contract every queue accepts cannot be a JPA entity. The contract also has to carry exactly what a worker needs, and nothing that only one queue implementation cares about.

## Decision

- `DeliveryTask` (a record in `beacon-api/dto`) is what the library passes around and what every queue implementation accepts.
- `DeliveryTaskEntity` (in `beacon-core/entity`) is a row of `notification_queue`. Only `DatabaseNotificationQueue` converts between the two.
- Whoever builds tasks (the expand step) builds `DeliveryTask`s and never touches the entity or its repository.
- `DeliveryTask` carries: `UUID taskId`, `UUID notificationId`, idempotency key, user ID, channel, type, priority, encrypted context, retry count, `createdAt`, `availableAt`.
- It does not carry `status` or `updated_at`; those are bookkeeping for the database queue only.
- `enqueue` returns nothing and throws on failure. For a broker it returns only once the broker has confirmed the message.
- **Tasks always wait in the database, also with a broker** (2026-12-20, register D-160). The expand step writes them to `notification_queue`. With a broker, the queue poller sends each task on when it is due (`QueueForwarder`) and then removes the row. The host's listener hands the message to `DeliveryHandler` (`beacon-api/port`). If the delivery must be tried again, `BrokerDeliveryHandler` puts the task back in the table.

## Consequences

- Any queue implementation can be swapped in without touching the code that builds tasks.
- The database queue's bookkeeping columns stay private to it.
- A failed `enqueue` throws. In the database that rolls back the transaction that is writing the tasks; from a broker it leaves the task in the table, to be offered again 10 seconds later without using up an attempt.
- A crash after the broker took a task and before its row is removed sends the task to the broker twice. The worker lock (register D-161, not built yet) is for that.
- The port has no `enqueueDelayed`, because `availableAt` already expresses a delay (register D-148).

## Alternatives rejected

- **A JPA entity as the shared contract.** Rejected because a broker message has no table row.
- **The listener saving through the repository directly.** Rejected because it made queue implementations impossible to swap.
- **`scheduledAt` on the task.** Rejected because the host's schedule is a wish set once, while `availableAt` is when the task may be picked up, which quiet hours and retries also move. The queue needs only `availableAt`.
- **`enqueue` returning a boolean.** Rejected because the caller already has the task and its ID, and a boolean can be ignored.

## In the code

- `beacon-api/src/main/java/io/github/abdulmalikalayande/beacon/api/dto/DeliveryTask.java`
- `beacon-api/src/main/java/io/github/abdulmalikalayande/beacon/api/port/NotificationQueue.java`
- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/queue/DatabaseNotificationQueue.java` (`enqueue` converts the task to an entity and sets `status` to `QUEUED`)
- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/entity/DeliveryTaskEntity.java`
- Tests: `DatabaseNotificationQueueTest` (`putIn_oneTask_savesOneRowWithAllFields`, `putIn_severalTasks_savesAll`, `putIn_null_rejectedClearly`); `RequestExpanderTest.task_carriesEveryField`.
- Not built yet: `enqueueDead` throws `UnsupportedOperationException` until item 9.
- `DatabaseNotificationQueue.claim` converts an entity back into a `DeliveryTask`.
