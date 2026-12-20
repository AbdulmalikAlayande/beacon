# Beacon roadmap

- Purpose: the single place that records what is built, what is next, which code findings are open, and which decisions are still open.
- Document status: Draft, last checked against the code on 2026-12-20

## How to read this file

Every other document describes design and behaviour; only this file records status. A ticked box means the code at the date above does it. Item numbers are the build order. Items 1 to 9 are agreed; items 10 to 16 are a **proposed** order, not final.

Design decisions are in [`docs/adr/`](adr/README.md). Gap (G-xx) and open-question (O-xx) numbers refer to the decision register, [`docs/archive/decision-register.md`](archive/decision-register.md).

## Items 1 to 9

### Item 1. Clock

- [x] `Clock` bean (`Clock.systemUTC()`, replaceable by the host) in `BeaconCoreConfig`
- [x] Fixed test clock in `BeaconCoreTestConfig`
- [x] No `Instant.now()`, `LocalTime.now()` or `LocalDateTime.now()` in `beacon-core/src/main`
- [ ] `deduplication_store.created_at` still comes from the database's `now()` (G-29)

### Item 2. The two tables

- [x] `V1__init_beacon_schema.sql`: `notification_queue` and `notification_status`
- [x] `DeliveryTaskEntity` and `NotificationStatusEntity`, with their repositories
- [x] `UNIQUE (idempotency_key, channel)` and the partial claim index
- [x] Beacon's own Flyway history table in tests (`beacon_flyway_schema_history`)
- [ ] Beacon's own Flyway instance in the starter (item 10)

### Item 3. Template engine

- [x] `DefaultTemplateEngine` with 25 tests
- [x] Delete `AdvancedTemplateEngine` (G-13)

### Item 4. Three deduplication stores

- [x] `DefaultDeduplicationStore` (in memory)
- [x] `JdbcDeduplicationStore` and `V2__create_deduplication_store.sql`
- [x] `RedisDeduplicationStore`
- [x] Same-key race tests for all three
- [ ] The JDBC store as the default bean, selected by a property (item 10)
- [ ] Retention for `deduplication_store` (register D-154)

### Item 5. Ingestion

- [x] `send()`: validate, encrypt the context, save the request row, claim the key, return `CREATED`
- [x] Channels, priority and quiet hours, worked out by the expand step
- [x] `SendTransactionTest`, `RequestExpanderTest`, `QuietHoursPolicyTest` (14), `AesGcmContextEncryptorTest` (8)

The first version, an after-commit listener ([ADR 0029](adr/0029-after-commit-listener-writes-queue-rows.md)), was replaced in item 6.

### Item 6. Request table and queue poller

Decisions: [ADR 0010](adr/0010-send-writes-request-row-transactional-outbox.md), [ADR 0017](adr/0017-delivery-task-is-the-queue-contract.md), [ADR 0018](adr/0018-claiming-the-database-queue.md).

- [x] `DatabaseNotificationQueue.enqueue`
- [x] Migration V3: `notification_request`, plus `priority_rank` and its index, `claim_id`, and `provider_message_id`
- [x] `send()` inserts the request row in the host's transaction; no event, no listener
- [x] The expand step (`RequestExpander`): lock a request row with `SKIP LOCKED`, expand it into channel tasks and status rows, and delete it, all in one transaction
- [x] Claim tasks: `claim(batchSize)` with `SKIP LOCKED`, setting `PROCESSING` and a new `claim_id`
- [x] Stuck-row recovery: `recoverStuck(timeout)`, clearing `claim_id`
- [x] The queue poller (`QueuePoller`; no bean starts it until there is a worker): each round recovers, expands, then claims, and never lets an exception escape
- [x] Rework the ingestion tests for the request table (now `SendTransactionTest` and `RequestExpanderTest`)
- [x] Fill in the stub tests in `DatabaseNotificationQueueTest` (24)
- [x] Fill in the stub tests for the poller (8, now `QueuePollerTest`)
- Decided 2026-12-20: register D-141 to D-148 and D-154

### Repairs before item 7

An audit against the original specification found places where the work had left the plan (register, section 16).

- [x] One channel cannot stop another: threads and claims for each channel (D-159)
- [x] Any queue can be used: the brokers are options again, `DeliveryHandler` is public, due tasks are sent to the broker, and the result of a delivery is recorded under its claim (D-160)
- [ ] The worker lock, for tasks that arrive through a broker (D-161)
- [ ] `beacon.*` properties and replaceable parts for everything built so far, and the encryptor interface in `beacon-api` (D-163)
- [ ] The status history shows `PROCESSING` and goes through the status tracker; logs may hold the user ID
- [ ] Sending on another channel when every provider for one fails, in the first version

### Item 7. Providers

Decision: [ADR 0019](adr/0019-providers-classification-rate-limits-circuit-breakers.md).

- [ ] A fake provider, for tests
- [ ] A provider registry returning a channel's providers in fallback order
- [ ] Error classification: 429 and 503 temporary, 400 permanent
- [ ] Vendor providers: Twilio, Termii, SendGrid, Mailgun, Firebase, with WireMock tests

### Item 8. The worker

Decisions: [ADR 0016](adr/0016-simple-template-engine-render-at-worker.md), [ADR 0019](adr/0019-providers-classification-rate-limits-circuit-breakers.md), [ADR 0020](adr/0020-delivery-suppression-outcomes-no-personal-data.md).

- [ ] The worker (`DeliveryWorker`), called by the queue poller, or through `BrokerDeliveryHandler` for a broker. One whole delivery must finish well within the stuck timeout (register D-147)
- [ ] Decrypt the context, look up the user again, render the template
- [ ] Check quiet hours again before sending a LOW task (register D-157)
- [ ] Suppression check before sending (`SuppressionList` implementation)
- [ ] Outbound rate limiter (token bucket per provider)
- [x] Circuit breaker per provider (`DefaultProviderCircuitBreaker`, #21)
- [ ] Fall back to the next provider when a circuit is open; never record a 429 as a failure
- [ ] On success: status `SENT` with the provider's name
- [ ] Tests proving no personal data in logs or failure reasons

### Item 9. Retries and dead letters

Decision: [ADR 0020](adr/0020-delivery-suppression-outcomes-no-personal-data.md).

- [ ] Temporary failure: `retry_count + 1`, exponential backoff on `available_at`, back to `QUEUED`
- [ ] Permanent failure or retry limit (recoveries of stuck tasks count towards it, but nothing stops them yet): dead letter (`FAILED`) with a reason free of personal data
- [ ] `enqueueDead`
- Decided 2026-12-20: 5 attempts, 30 seconds doubling to 1 hour (register D-144)

## After item 9 (proposed order, not final)

- **Item 10. Starter auto-configuration and wiring** (the first usable version): every bean registered with `@Bean` and conditions (including the poller, with `QueueForwarder` when `QueueSelection.forwardsTasks()`) ([ADR 0005](adr/0005-beans-registered-with-bean-never-component.md)); the default dedup store and its property; the encryption key property (register D-149); Beacon's own Flyway instance, with `baselineVersion=0` ([ADR 0007](adr/0007-flyway-owns-the-schema.md)).
- **Item 11. Webhooks** with delivery status and automatic suppression ([ADR 0021](adr/0021-webhooks-hmac-and-daily-reconciliation.md)).
- **Item 12. `getStatus`.**
- **Item 13. Batch sends** ([ADR 0022](adr/0022-batch-sends.md)).
- **Item 14. Reconciliation** ([ADR 0021](adr/0021-webhooks-hmac-and-daily-reconciliation.md)).
- **Item 15. `beacon-test` fixtures** for host applications.
- **Item 16. First release.**

## Later phases

Monthly partitioning of `notification_status`, monitoring and alerting, and a dead-letter dashboard (register D-111). None is designed yet.

## Code findings

Every gap from the decision register, as work items; a ticked box is fixed. Each line names the gap; the register has the full description and evidence.

### Production code and schema

- [x] G-01 `beacon-api` depends on Spring (POM, `BeaconApiApplication`, an unused `@Validated` import)
- [x] G-02 The queue bean was declared twice (fixed in #23)
- [ ] G-08 `sendBatch`, `getStatus` and `cancelScheduled` are not built (they now throw `UnsupportedOperationException`)
- [x] G-09 `NotificationStatusEntity.equals` threw when the ID was null
- [x] G-10 `JdbcDeduplicationStore` logged a normal duplicate at ERROR with a stack trace
- [x] G-11 `beacon-core` depends on `spring-boot-starter-webmvc`
- [x] G-12 Initializr classes, `application.properties` and `spring-boot-maven-plugin` in every module
- [x] G-13 `AdvancedTemplateEngine` is an empty stub
- [ ] G-15 `deduplication_store` has no cleanup
- [x] G-16 Stale `//todo` in the listener
- [x] G-17 A listener failure after commit lost the notification (closed by item 6)
- [ ] G-18 No beans for the service, expand step, poller, dedup stores, encryptor, registry or template engine (item 10)
- [x] G-19 `beacon-api` and the starter use the wrong groupId
- [ ] G-20 `DeliveryTaskEntity` does not implement `Persistable`, so every insert runs a select first
- [ ] G-21 The in-memory dedup store enforces retention only when full
- [x] G-22 A null `enabledChannels` threw a `NullPointerException` in the listener
- [ ] G-23 `uuidFrom` marks a derived UUID as version 4 and throws a bare `RuntimeException`
- [ ] G-24 Null collection elements fail before validation runs
- [ ] G-25 `notificationId` is a `UUID` in some types and a `String` in others
- [ ] G-26 Status rows are linked to queue rows only by key and channel
- [ ] G-27 The Clock is read several times per task
- [x] G-28 Explicit channels are not checked against the type's channels (intended, register D-153)
- [ ] G-29 `deduplication_store` gets its ID and `created_at` from the database
- [ ] G-30 The `notification_status` indexes on `(status)` do not support time-range queries
- [ ] G-31 No CHECK constraints on enum columns
- [ ] G-32 The encryptor does not wrap Jackson exceptions and binds no additional authenticated data
- [x] G-33 The `PAYMENT_RECEIPT` Javadoc says "High priority"
- [ ] G-34 "Outbox" names in the V1 comment and test class names
- [x] G-35 Only `QUEUED` is written before delivery (intended, register D-156)

### Build and packaging

- [x] G-36 The root POM sets the compiler to source and target 6
- [x] G-37 Only `beacon-core` inherits the root POM; the starter and `beacon-test` depend on no Beacon module
- [x] G-38 The root `mvnw` and `mvnw.cmd` contain unfilled placeholders, and the wrapper jar is gitignored
- [x] G-39 Testcontainers is pinned to 1.21.4 while the comment says 2.x
- [x] G-40 `beacon-core`'s `application.properties` would land on hosts' classpath
- [x] G-41 `beacon-core` hard-codes the `beacon-api` version
- [ ] G-51 The licence is not settled (O-18)

### Tests

- [x] G-03 `DatabaseNotificationQueueTest` never cleared `notification_queue`
- [x] G-42 `BeaconCoreConfigTest` failed because of G-02 (fixed in #23)
- [x] G-43 `putIn_null_rejectedClearly` expected a validation error that nothing raised (fixed in #24)
- [ ] G-44 Tests that pass for the wrong reason
- [ ] G-45 A leftover `main` method that loops forever
- [ ] G-46 Two `await()` calls without a timeout
- [ ] G-47 Weak checks in `NotificationServiceImplementationTest`
- [ ] G-48 Duplicated and copy-pasted tests
- [ ] G-49 `TestEncryptionUtil` uses AES/ECB
- [ ] G-50 No test documents the in-memory and Redis rollback limitation

## Open decisions

| ID | Question | Needed by |
|---|---|---|
| O-18 | Which licence | Before outside contributions |
| O-22 | How batch sends fit the request-row design | Item 13 |
