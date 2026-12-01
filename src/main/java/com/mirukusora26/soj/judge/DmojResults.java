package com.mirukusora26.soj.judge;

import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

final class DmojResults {
    // Individual result bit flags and overall priority follow DMOJ judge-server v5 / site bridge.
    private static final int[] FLAGS = {4, 8, 64, 2, 16, 1, 32};
    private static final String[] FLAG_VERDICTS = {"TLE", "MLE", "OLE", "RTE", "IR", "WA", "SC"};
    private static final List<String> OVERALL_PRIORITY = List.of("SC", "AC", "WA", "MLE", "TLE", "IR", "RTE", "OLE");
    private static final Pattern ANSI = Pattern.compile("\\x1B\\[[0-?]*[ -/]*[@-~]");

    private final List<Integer> caseNumbers;
    private final Map<Integer, JudgeQueue.CaseResult> cases = new HashMap<>();

    DmojResults(List<Integer> caseNumbers) {
        this.caseNumbers = caseNumbers;
    }

    void append(JsonNode items) throws IOException {
        if (!items.isArray() || items.size() > caseNumbers.size()) {
            throw new IOException("Invalid DMOJ case results");
        }
        for (JsonNode item : items) {
            int position = unsignedInt(item.path("position"));
            if (position < 1 || position > caseNumbers.size()) {
                throw new IOException("DMOJ position does not match the problem package");
            }
            int number = caseNumbers.get(position - 1);
            String verdict = caseVerdict(unsignedInt(item.path("status")));
            double elapsed = item.path("time").asDouble(Double.NaN) * 1000;
            if (!item.path("time").isNumber() || !Double.isFinite(elapsed) || elapsed < 0 || elapsed > Integer.MAX_VALUE) {
                throw new IOException("Invalid DMOJ execution time");
            }
            var result = new JudgeQueue.CaseResult(number, verdict, (int) Math.round(elapsed), unsignedInt(item.path("memory")));
            var previous = cases.putIfAbsent(number, result);
            if (previous != null && !previous.equals(result)) {
                throw new IOException("DMOJ returned conflicting results for one test case");
            }
        }
    }

    private static int unsignedInt(JsonNode field) throws IOException {
        if (!field.isIntegralNumber() || !field.canConvertToInt() || field.intValue() < 0) {
            throw new IOException("Invalid DMOJ numeric field");
        }
        return field.intValue();
    }

    private static String caseVerdict(int flags) throws IOException {
        if ((flags & ~127) != 0) {
            throw new IOException("Unexpected DMOJ verdict flag");
        }
        for (int index = 0; index < FLAGS.length; index++) {
            if ((flags & FLAGS[index]) != 0) {
                return FLAG_VERDICTS[index];
            }
        }
        return "AC";
    }

    Summary summarize() throws IOException {
        if (cases.isEmpty() || cases.size() != caseNumbers.size()) {
            throw new IOException("DMOJ completed without all case results");
        }
        long time = 0;
        int memory = 0;
        int severity = 0;
        boolean skippedCase = false;
        for (var result : cases.values()) {
            time += result.timeMs();
            memory = Math.max(memory, result.memoryKib());
            severity = Math.max(severity, OVERALL_PRIORITY.indexOf(result.verdict()));
            skippedCase |= result.verdict().equals("SC");
        }
        if ((skippedCase && severity < 2) || time > Integer.MAX_VALUE) {
            throw new IOException("Invalid DMOJ result summary");
        }
        return new Summary(OVERALL_PRIORITY.get(severity), (int) time, memory, cases.values());
    }

    static String compileDiagnostic(JsonNode field) {
        if (!field.isString()) {
            return null;
        }
        // Strip terminal escape sequences and control characters before storing owner-only diagnostics.
        String raw = field.stringValue();
        String stripped = ANSI.matcher(raw.substring(0, Math.min(raw.length(), 8192))).replaceAll("");
        var cleaned = new StringBuilder();
        stripped.codePoints().filter(codePoint -> codePoint == '\n' || codePoint == '\t'
                        || (!Character.isISOControl(codePoint) && Character.getType(codePoint) != Character.FORMAT
                        && Character.getType(codePoint) != Character.SURROGATE))
                .limit(4096).forEach(cleaned::appendCodePoint);
        return cleaned.toString();
    }

    record Summary(String verdict, int timeMs, int memoryKib, Collection<JudgeQueue.CaseResult> cases) {}
}
