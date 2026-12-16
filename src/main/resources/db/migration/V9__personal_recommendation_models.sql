-- 사용자별로 가장 최근에 학습한 계수만 보관한다. 원본 제출과 정답 기록은 복제하지 않는다.
CREATE TABLE recommendation_models (
    owner_user_id bigint PRIMARY KEY CHECK (owner_user_id > 0),
    model_version varchar(40) NOT NULL,
    trained_before timestamptz NOT NULL,
    sample_count integer NOT NULL CHECK (sample_count > 0),
    coefficients double precision[] NOT NULL CHECK (
        array_ndims(coefficients) = 1 AND cardinality(coefficients) BETWEEN 1 AND 64
        AND array_position(coefficients, NULL) IS NULL
    )
);
