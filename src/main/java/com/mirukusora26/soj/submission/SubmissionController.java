package com.mirukusora26.soj.submission;

import com.mirukusora26.sbe.starter.CoreDelegationClient;
import com.mirukusora26.soj.web.JsonRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
class SubmissionController {
    private static final String SELF = "oj.self";
    private static final String MANAGE = "oj.manage";
    private static final int MAX_SOURCE_BYTES = 64 * 1024;
    private static final int MAX_STRATEGY_BYTES = 16 * 1024;
    private static final int MAX_REQUEST_BYTES = 6 * (MAX_SOURCE_BYTES + MAX_STRATEGY_BYTES) + 4096;
    private static final Pattern LANGUAGE = Pattern.compile("[A-Z0-9]{1,16}");
    private static final Set<String> STATUSES = Set.of("PENDING", "RUNNING", "FINISHED");
    private static final Set<String> VERDICTS = Set.of("AC", "WA", "CE", "RTE", "TLE", "MLE", "OLE", "IR", "IE");

    private final CoreDelegationClient core;
    private final ObjectMapper mapper;
    private final SubmissionService submissions;

    SubmissionController(CoreDelegationClient core, ObjectMapper mapper, SubmissionService submissions) {
        this.core = core;
        this.mapper = mapper;
        this.submissions = submissions;
    }

    record SubmissionRequest(Long problemId, String language, String sourceCode, JsonNode decompositionStrategy) {}
    record SubmissionResponse(long id, int solutionVersion) {}
    record RejudgeResponse(long submissionId, int attemptNo) {}

    @PostMapping(path = "/submissions", consumes = {"application/json", "application/*+json"})
    ResponseEntity<SubmissionResponse> submit(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "Idempotency-Key", required = false) String requestKey,
            HttpServletRequest http) throws IOException {
        long userId = core.requireUser(authorization, SELF);
        var key = requestKey(requestKey);
        var request = JsonRequest.read(mapper, http.getInputStream(), MAX_REQUEST_BYTES, SubmissionRequest.class);
        if (request.problemId() == null || request.problemId() < 1) {
            throw badInput("유효한 문제 ID를 지정하세요.");
        }
        if (request.language() == null || !LANGUAGE.matcher(request.language()).matches()) {
            throw badInput("유효한 채점 언어 ID를 지정하세요.");
        }
        var source = request.sourceCode();
        if (source == null || source.isBlank() || source.indexOf('\0') >= 0
                || !StandardCharsets.UTF_8.newEncoder().canEncode(source)) {
            throw badInput("유효한 UTF-8 제출 소스코드를 입력하세요.");
        }
        if (source.getBytes(StandardCharsets.UTF_8).length > MAX_SOURCE_BYTES) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "소스코드는 64 KiB까지 제출할 수 있습니다.");
        }
        String strategy = strategy(request.decompositionStrategy());
        var result = submissions.create(userId, request.problemId(), request.language(), source, strategy, key);
        var body = new SubmissionResponse(result.id(), result.solutionVersion());
        return result.created()
                ? ResponseEntity.created(URI.create(http.getContextPath() + "/submissions/" + result.id())).body(body)
                : ResponseEntity.ok(body);
    }

    @GetMapping("/submissions")
    SubmissionService.Page list(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Long problemId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String verdict,
            @RequestParam(defaultValue = "25") int limit) {
        long userId = core.requireUser(authorization, SELF);
        if ((beforeId != null && beforeId < 1) || (problemId != null && problemId < 1) || limit < 1 || limit > 100) {
            throw badInput("목록 필터와 페이지 크기를 확인하세요.");
        }
        if ((status != null && !STATUSES.contains(status)) || (verdict != null && !VERDICTS.contains(verdict))) {
            throw badInput("채점 상태 또는 판정 필터를 확인하세요.");
        }
        return submissions.list(userId, beforeId, problemId, status, verdict, limit);
    }

    @GetMapping("/submissions/{id}")
    SubmissionService.Summary get(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable long id) {
        return submissions.get(core.requireUser(authorization, SELF), id);
    }

    @GetMapping("/submissions/{id}/source")
    SubmissionService.Source source(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable long id) {
        return submissions.source(core.requireUser(authorization, SELF), id);
    }

    @GetMapping("/submissions/{id}/attempts")
    List<SubmissionService.Attempt> attempts(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable long id) {
        return submissions.attempts(core.requireUser(authorization, SELF), id);
    }

    @GetMapping("/submissions/{id}/attempts/{attemptNo}")
    SubmissionService.AttemptDetail attemptDetail(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable long id, @PathVariable int attemptNo) {
        return submissions.attemptDetail(core.requireUser(authorization, SELF), id, attemptNo);
    }

    @PostMapping("/admin/submissions/{id}/rejudge")
    ResponseEntity<RejudgeResponse> rejudge(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable long id) {
        core.requireUser(authorization, MANAGE);
        return ResponseEntity.accepted().body(new RejudgeResponse(id, submissions.rejudge(id)));
    }

    private static UUID requestKey(String header) {
        if (header == null) {
            return null;
        }
        if (header.length() == 36) {
            try {
                var key = UUID.fromString(header);
                if (key.toString().equalsIgnoreCase(header)) {
                    return key;
                }
            } catch (IllegalArgumentException ignored) {
                // 모든 잘못된 UUID를 같은 400 응답으로 처리한다.
            }
        }
        throw badInput("Idempotency-Key는 UUID여야 합니다.");
    }

    private static String strategy(JsonNode value) {
        if (value == null || value.isNull()) {
            return "";
        }
        if (!value.isString()) {
            throw badInput("문제 분해 전략을 문자열로 입력하세요.");
        }
        String strategy = value.asString();
        if (strategy.indexOf('\0') >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(strategy)) {
            throw badInput("유효한 UTF-8 문제 분해 전략을 입력하세요.");
        }
        if (strategy.getBytes(StandardCharsets.UTF_8).length > MAX_STRATEGY_BYTES) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "문제 분해 전략은 16 KiB까지 저장할 수 있습니다.");
        }
        return strategy;
    }

    private static ResponseStatusException badInput(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
