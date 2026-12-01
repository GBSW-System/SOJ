package com.mirukusora26.soj.judge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class DmojResultsTests {
    private final JsonMapper mapper = new JsonMapper();

    @Test
    void mapsWirePositionsToOriginalCaseNumbersAndAggregatesResults() throws IOException {
        var results = new DmojResults(List.of(2, 8, 11));
        results.append(mapper.readTree("""
                [{"position":1,"status":0,"time":0.001,"memory":128},
                 {"position":2,"status":1,"time":0.003,"memory":256}]
                """));
        results.append(mapper.readTree("""
                [{"position":3,"status":9,"time":0.011,"memory":512}]
                """));

        var summary = results.summarize();
        assertThat(summary.verdict()).isEqualTo("MLE");
        assertThat(summary.timeMs()).isEqualTo(15);
        assertThat(summary.memoryKib()).isEqualTo(512);
        assertThat(summary.cases()).containsExactlyInAnyOrder(
                new JudgeQueue.CaseResult(2, "AC", 1, 128),
                new JudgeQueue.CaseResult(8, "WA", 3, 256),
                new JudgeQueue.CaseResult(11, "MLE", 11, 512));
    }

    @Test
    void doesNotAcceptAnIncompleteResultAsAc() throws IOException {
        var results = new DmojResults(List.of(1, 2));
        results.append(mapper.readTree("[{\"position\":1,\"status\":0,\"time\":0,\"memory\":0}]"));

        assertThatThrownBy(results::summarize).isInstanceOf(IOException.class);
    }

    @Test
    void sanitizesCompilerDiagnosticsBeforePersistence() {
        var node = mapper.getNodeFactory().stringNode("\u001b[31merror\u001b[0m\n\0" + "x".repeat(5000));

        assertThat(DmojResults.compileDiagnostic(node)).startsWith("error\n").hasSize(4096)
                .doesNotContain("\u001b", "\0");
    }
}
