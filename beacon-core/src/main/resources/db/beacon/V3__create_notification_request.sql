-- V3__create_notification_request.sql

-- One row per send(), written in the host's own transaction, so it exists if and only if the
-- host's work committed. The queue poller expands it into channel tasks and then deletes it.
-- Rows that cannot be expanded stay, with a reason, because nothing else records them.
CREATE TABLE notification_request (
    notification_id UUID PRIMARY KEY,
    idempotency_key VARCHAR(255) NOT NULL,
    user_id VARCHAR(255) NOT NULL,
    type VARCHAR(50) NOT NULL,
    -- As sent by the host. NULL means "use the type's priority".
    priority VARCHAR(50),
    -- Comma-separated channel names. NULL means "use the type's channels".
    preferred_channels VARCHAR(255),
    encrypted_context TEXT,
    scheduled_at TIMESTAMPTZ,
    -- When send() was called. Quiet hours are measured from this, never from the time of expansion.
    requested_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(50) NOT NULL,
    retry_count INT NOT NULL DEFAULT 0,
    failure_reason TEXT,
    -- When the next expansion attempt may run.
    available_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    -- A missing priority sorts with MEDIUM: the type's priority is only known during expansion.
    priority_rank SMALLINT NOT NULL GENERATED ALWAYS AS (
        CASE priority WHEN 'HIGH' THEN 0 WHEN 'LOW' THEN 2 ELSE 1 END
    ) STORED,

    CONSTRAINT uq_request_idempotency UNIQUE (idempotency_key)
);

CREATE INDEX idx_notification_request_pending
    ON notification_request (priority_rank, available_at) WHERE status = 'PENDING';

-- Priority is stored as text, which sorts HIGH, LOW, MEDIUM. The database computes the rank,
-- so it can never disagree with the priority.
ALTER TABLE notification_queue
    ADD COLUMN priority_rank SMALLINT NOT NULL GENERATED ALWAYS AS (
        CASE priority WHEN 'HIGH' THEN 0 WHEN 'LOW' THEN 2 ELSE 1 END
    ) STORED;

-- Which claim holds the row. PROCESSING alone does not say whose it is: after a recovery and a
-- second claim, the first worker must no longer be able to touch the task, or both would send it.
ALTER TABLE notification_queue ADD COLUMN claim_id UUID;

-- Tasks are claimed by priority, then oldest first.
DROP INDEX idx_notification_queue_poll;
CREATE INDEX idx_notification_queue_claim
    ON notification_queue (priority_rank, available_at) WHERE status = 'QUEUED';

-- Finds tasks whose server died while delivering them.
CREATE INDEX idx_notification_queue_stuck
    ON notification_queue (updated_at) WHERE status = 'PROCESSING';

-- Every channel of a notification shares its notification_id, so a provider's webhook
-- can only be matched to a row by the ID the provider gave the message.
ALTER TABLE notification_status ADD COLUMN provider_message_id VARCHAR(255);
CREATE INDEX idx_notification_status_provider_message
    ON notification_status (provider, provider_message_id) WHERE provider_message_id IS NOT NULL;
