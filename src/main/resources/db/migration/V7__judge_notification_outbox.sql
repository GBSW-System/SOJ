-- 채점 결과가 저장된 트랜잭션에서 코어 알림의 전송 예약도 기록한다.
CREATE TABLE judge_notification_outbox (
    attempt_id bigint PRIMARY KEY REFERENCES judge_attempts(id) ON DELETE CASCADE,
    attempts smallint NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 12),
    next_attempt_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    created_at timestamptz NOT NULL DEFAULT statement_timestamp()
);

CREATE INDEX ix_judge_notification_due ON judge_notification_outbox (next_attempt_at, attempt_id)
    WHERE attempts < 12;
