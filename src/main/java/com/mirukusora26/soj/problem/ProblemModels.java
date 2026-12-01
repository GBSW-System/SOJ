package com.mirukusora26.soj.problem;

import java.time.OffsetDateTime;
import java.util.List;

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
            List<TestCase> testCases) {}

    record CreateInput(String code, RevisionInput revision) {}

    record PublishInput(Integer revision, Integer expectedPublishedRevision) {}

    record ProblemSummary(
            long id,
            String code,
            int revision,
            String title,
            int timeLimitMs,
            int memoryLimitKib,
            List<String> languages) {}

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
            List<String> hints) {}

    record AdminProblem(long id, String code, Integer publishedRevision) {}

    record AdminProblemPage(List<AdminProblem> items, Long nextBeforeId) {}

    record RevisionUpdated(long id, String code, int revision, Integer publishedRevision) {}

    record RevisionSummary(int revision, String title, long createdByUserId, OffsetDateTime createdAt) {}

    record RevisionPage(
            long id, String code, Integer publishedRevision, List<RevisionSummary> items, Integer nextBeforeRevision) {}

    record AdminRevision(ProblemDetail detail, List<TestCase> testCases) {}
}
