-- 제출 당시의 난이도와 태그가 이후 문제 수정에 따라 달라지지 않도록 버전별로 저장한다.
CREATE FUNCTION valid_problem_tags(tags TEXT[])
RETURNS BOOLEAN LANGUAGE SQL IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT cardinality(tags) <= 10
       AND COALESCE(array_ndims(tags), 1) = 1
       AND cardinality(tags) = count(DISTINCT tag COLLATE "C")
    FROM unnest(tags) AS t(tag)
    WHERE tag COLLATE "C" ~ '^[a-z0-9가-힣][a-z0-9가-힣_-]{0,31}$'
$$;

ALTER TABLE problem_revisions
    ADD COLUMN difficulty SMALLINT NOT NULL DEFAULT 3,
    ADD COLUMN tags TEXT[] NOT NULL DEFAULT '{}',
    ADD CONSTRAINT chk_problem_revisions_difficulty CHECK (difficulty BETWEEN 1 AND 5),
    ADD CONSTRAINT chk_problem_revisions_tags CHECK (valid_problem_tags(tags));
