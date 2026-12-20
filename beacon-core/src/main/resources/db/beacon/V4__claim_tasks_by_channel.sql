-- V4__claim_tasks_by_channel.sql

-- Tasks are claimed for each channel separately, so that a channel whose provider hangs cannot hold
-- up the others. Without the channel in the index, looking for a push task reads every waiting email.
DROP INDEX idx_notification_queue_claim;
CREATE INDEX idx_notification_queue_claim_by_channel
    ON notification_queue (channel, priority_rank, available_at) WHERE status = 'QUEUED';
