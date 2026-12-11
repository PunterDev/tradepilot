-- The debit remains the immutable source of amount, allocation and owner.
-- Resource IDs describe the result destination; a deleted result must not erase an unsettled debit.
CREATE TABLE async_ai_credit_settlement (
    debit_id bigint PRIMARY KEY REFERENCES ai_credit_usage(id) ON DELETE CASCADE,
    job_kind varchar(24) NOT NULL CHECK (job_kind IN ('TRADE_REVIEW', 'TRADE_ANALYSIS', 'DAILY_COACH', 'WEEKLY_COACH')),
    resource_id bigint NOT NULL CHECK (resource_id > 0),
    allowance_plan varchar(8) NOT NULL CHECK (allowance_plan IN ('FREE', 'PRO')),
    allowance_start timestamp NOT NULL,
    allowance_end timestamp NOT NULL CHECK (allowance_end > allowance_start),
    state varchar(16) NOT NULL CHECK (state IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'REVERSED')),
    deadline timestamp NOT NULL,
    settled_at timestamp,
    monthly_restored boolean NOT NULL DEFAULT false,
    CHECK ((settled_at IS NULL) = (state IN ('QUEUED', 'RUNNING'))),
    CHECK (NOT monthly_restored OR state = 'REVERSED')
);

-- A resource can be refreshed after settlement, but only one paid attempt may own it at a time.
CREATE UNIQUE INDEX uq_async_ai_settlement_active_resource
    ON async_ai_credit_settlement (job_kind, resource_id)
    WHERE state IN ('QUEUED', 'RUNNING');

CREATE INDEX idx_async_ai_settlement_recovery
    ON async_ai_credit_settlement (deadline, debit_id)
    WHERE state IN ('QUEUED', 'RUNNING');

ALTER TABLE async_ai_credit_settlement ENABLE ROW LEVEL SECURITY;
