package com.mirukusora26.soj.problem;

import java.time.OffsetDateTime;
import java.util.List;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

final class ProblemModels {
    private ProblemModels() {}

    record Language(String code, String displayName) {}

    record Example(String input, String output, String explanation) {}

    record TestCase(byte[] inputBase64, byte[] outputBase64) {}

    record RevisionInput(
            String title,
            String statement,
            String inputDescription,
            String outputDescription,
            Integer timeLimitMs,
            Integer memoryLimitKib,
            List<String> languages,
            List<Example> examples,
            List<String> hints,
            List<TestCase> testCases,
            @JsonDeserialize(using = DifficultyReader.class) Integer difficulty,
            @JsonDeserialize(contentUsing = TagReader.class) List<String> tags) {}

    // 숫자형 태그와 소수 난이도가 문자열·정수로 자동 변환되어 학습 데이터에 섞이지 않도록 한다.
    static final class DifficultyReader extends ValueDeserializer<Integer> {
        @Override
        public Integer deserialize(JsonParser parser, DeserializationContext context) {
            return parser.hasToken(JsonToken.VALUE_NUMBER_INT) ? parser.getIntValue()
                    : context.reportInputMismatch(Integer.class, "난이도는 정수로 입력하세요.");
        }
    }

    static final class TagReader extends ValueDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) {
            return parser.hasToken(JsonToken.VALUE_STRING) ? parser.getString()
                    : context.reportInputMismatch(String.class, "태그는 문자열로 입력하세요.");
        }
    }

    record CreateInput(String code, RevisionInput revision) {}

    record PublishInput(Integer revision, Integer expectedPublishedRevision) {}

    record ProblemSummary(
            long id,
            String code,
            int revision,
            String title,
            int timeLimitMs,
            int memoryLimitKib,
            List<String> languages,
            int difficulty,
            List<String> tags) {}

    record ProblemPage(List<ProblemSummary> items, Long nextBeforeId) {}

    record ProblemDetail(
            long id,
            String code,
            int revision,
            String title,
            String statement,
            String inputDescription,
            String outputDescription,
            int timeLimitMs,
            int memoryLimitKib,
            List<String> languages,
            List<Example> examples,
            List<String> hints,
            int difficulty,
            List<String> tags) {}

    record AdminProblem(long id, String code, Integer publishedRevision) {}

    record AdminProblemPage(List<AdminProblem> items, Long nextBeforeId) {}

    record RevisionUpdated(long id, String code, int revision, Integer publishedRevision) {}

    record RevisionSummary(int revision, String title, long createdByUserId, OffsetDateTime createdAt,
            int difficulty, List<String> tags) {}

    record RevisionPage(
            long id, String code, Integer publishedRevision, List<RevisionSummary> items, Integer nextBeforeRevision) {}

    record AdminRevision(ProblemDetail detail, List<TestCase> testCases) {}
}
