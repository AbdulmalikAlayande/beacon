# 0015. Deduplication claims a key in one atomic step, with three stores

- Status: Accepted
- Date: 2026-11-02, amended 2026-12-19
- Register entries: D-039, D-070, D-071, D-072
- Document status: Approved, last checked against the code on 2026-11-02

## Context

The same trigger can reach `send()` twice: a billing service fires the same webhook twice, or two requests race. Deduplication has to happen in `send()`, before the channels are known, so the per-channel unique constraint on `notification_status` cannot do this job. A check that reads first and writes second lets two simultaneous calls both pass. Hosts also differ: some want a durable store on PostgreSQL, some already run Redis, and tests want something with no infrastructure.

## Decision

- **One atomic claim.** `DeduplicationStore.markSeen` checks and claims the key in one atomic operation and throws `DuplicateNotificationException` if the key was already claimed. `isSeen` is a read-only query for status checks and is never used to make the dedup decision.
- **A separate table** for the JDBC store: `deduplication_store`, with `UNIQUE (idempotency_key)`.
- **Three stores:**
  - **In-memory** (`DefaultDeduplicationStore`): `ConcurrentHashMap.putIfAbsent`. Bounded at 100,000 keys with a one-hour retention window; when full, expired keys are removed first, then the oldest. Best effort only, and lost on restart. Its eviction is deliberately not polished further.
  - **JDBC** (`JdbcDeduplicationStore`): inserts into `deduplication_store` with `ON CONFLICT (idempotency_key) DO NOTHING`, and the unique constraint is the check. No row inserted means a duplicate, which becomes `DuplicateNotificationException`; database errors become `NotificationException`.
  - **Redis** (`RedisDeduplicationStore`): `SET key value NX` with a TTL (24 hours by default since #24) under a configurable key prefix, `beacon:dedup:` by default. Redis expires keys itself.
- **Default:** the JDBC store, with a property to select another.
- **Rollback:** the JDBC store's insert joins the host's transaction, so its claim rolls back with the host and the host can retry the same key. The in-memory and Redis stores are outside the transaction, so after a rollback the key stays claimed and a retry is rejected. This is a documented limitation of those two stores, with no compensation.

## Consequences

- `send()` claims the key after it has saved the request, so a failed save never uses up a key (ADR 0010).
- While a request waits to be expanded, its own unique key also rejects a duplicate, even if the store has forgotten the key.
- Two simultaneous requests with the same key can never both pass in the JDBC and Redis stores. In the in-memory store they can when it is full, because it evicts a key to make room.
- A duplicate raises no database error, so the host can catch `DuplicateNotificationException` and still commit its transaction. The exception is a host transaction at `REPEATABLE READ` or stricter: if another transaction claimed the key after the host's transaction took its snapshot, PostgreSQL reports a serialization failure, and the host must retry its transaction as it would for any other.
- Only the JDBC store gives a correct retry after a host rollback. A host that chooses the in-memory or Redis store accepts that limitation.
- Nothing yet deletes old rows from `deduplication_store`, so it grows forever. Rows older than 30 days will be deleted by the poller tick (register D-154, not built yet).
- The port has no delivery lock. `SKIP LOCKED`, `PROCESSING` and `claim_id` do that job (ADR 0018).

## Alternatives rejected

- **A plain insert that catches `DuplicateKeyException`** (the first version, replaced 2026-12-19). Rejected because PostgreSQL aborts the whole transaction on any error, so a duplicate stopped the host from committing its own work.
- **Read first, then write.** Rejected because two simultaneous calls can both pass the read.
- **`isDuplicate` on the port.** Removed because it did the same as `isSeen`.
- **Using the per-channel constraint on `notification_status`.** Rejected because deduplication happens before the channels are known.
- **Compensating for a rollback in the in-memory and Redis stores** (releasing the claim). Not adopted; the limitation is documented instead.

## In the code

- `beacon-api/src/main/java/io/github/abdulmalikalayande/beacon/api/port/DeduplicationStore.java`
- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/dedup/DefaultDeduplicationStore.java`
- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/dedup/JdbcDeduplicationStore.java`
- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/dedup/RedisDeduplicationStore.java`
- `beacon-core/src/main/resources/db/beacon/V2__create_deduplication_store.sql`
- Tests: `DefaultDeduplicationStoreTest`, `JdbcDeduplicationStoreTest`, `RedisDeduplicationStoreTest` (each with a 20-thread same-key race); `JdbcDeduplicationStoreTest.duplicateInsideHostTransaction_hostCanCatchItAndStillCommit`; `SendTransactionTest.hostFails_nothingIsSaved_andTheKeyIsFree`.
- Not yet true:
  - The in-memory store enforces its retention only when full, and `isSeen` ignores expiry (register G-21).
  - `deduplication_store` gets its ID and `created_at` from the database (G-29).
  - No test documents the in-memory and Redis rollback limitation (G-50).
- Not built yet: the default-store wiring and its selection property.
