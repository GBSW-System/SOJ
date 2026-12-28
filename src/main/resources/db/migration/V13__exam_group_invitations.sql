-- 기본 그룹은 기존 선정 명단을 유지한다. 초대 전용 그룹은 공지 전에 수락한 사람만 확정한다.
ALTER TABLE exam_groups ADD COLUMN invite_only boolean NOT NULL DEFAULT false;

CREATE TABLE exam_group_invitations (
    group_id bigint NOT NULL REFERENCES exam_groups,
    user_id bigint NOT NULL CHECK (user_id > 0),
    token_hash bytea NOT NULL UNIQUE CHECK (octet_length(token_hash) = 32),
    issued_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires_at timestamptz NOT NULL CHECK (expires_at > issued_at),
    accepted_at timestamptz,
    CHECK (accepted_at IS NULL OR accepted_at < expires_at),
    PRIMARY KEY (group_id, user_id)
);
