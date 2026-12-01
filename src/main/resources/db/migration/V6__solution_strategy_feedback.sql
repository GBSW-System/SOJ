CREATE TABLE submission_solution_strategy_feedback (
    submission_id BIGINT PRIMARY KEY REFERENCES submission_solution_versions (submission_id),
    claim_token UUID,
    claim_expires_at TIMESTAMPTZ,
    score INTEGER CHECK (score BETWEEN 0 AND 100),
    feedback TEXT CHECK (OCTET_LENGTH(feedback) <= 16384 AND feedback ~ '[^[:space:]]'),
    created_at TIMESTAMPTZ,
    CONSTRAINT chk_solution_strategy_feedback_state CHECK (
        (claim_token IS NOT NULL AND claim_expires_at IS NOT NULL
            AND score IS NULL AND feedback IS NULL AND created_at IS NULL)
        OR (claim_token IS NULL AND claim_expires_at IS NULL
            AND score IS NOT NULL AND feedback IS NOT NULL AND created_at IS NOT NULL)
    )
);
