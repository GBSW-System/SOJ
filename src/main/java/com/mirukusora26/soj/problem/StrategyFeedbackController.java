package com.mirukusora26.soj.problem;

import com.mirukusora26.sbe.starter.CoreDelegationClient;
import com.mirukusora26.soj.submission.SolutionVersionService;
import com.mirukusora26.soj.web.JsonRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static com.mirukusora26.sbe.starter.CoreAiClient.REQUEST_ID_HEADER;
import static com.mirukusora26.soj.problem.SojChatClient.SELF_SCOPE;

@RestController
class StrategyFeedbackController {
    private final ProblemService problems;
    private final CoreDelegationClient delegations;
    private final SojChatClient chat;
    private final SolutionVersionService versions;
    private final ObjectMapper mapper;

    StrategyFeedbackController(ProblemService problems, CoreDelegationClient delegations, SojChatClient chat,
                               SolutionVersionService versions, ObjectMapper mapper) {
        this.problems = problems;
        this.delegations = delegations;
        this.chat = chat;
        this.versions = versions;
        this.mapper = mapper;
    }

    private record FeedbackRequest(JsonNode allowExternalProcessing) {}

    @PostMapping(path = "/problems/{problemId}/solution-versions/{version}/strategy-feedback",
            consumes = {"application/json", "application/*+json"})
    ResponseEntity<?> review(@PathVariable long problemId, @PathVariable int version,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            HttpServletRequest request) throws IOException {
        long ownerId = delegations.requireUser(token, SELF_SCOPE);
        var input = JsonRequest.read(mapper, request.getInputStream(), 4096, FeedbackRequest.class);
        var consent = input.allowExternalProcessing();
        if (consent == null || !consent.isBoolean() || !consent.booleanValue()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "AI 제공자에 문제와 전략을 전송하는 데 동의해야 합니다.");
        }
        var saved = versions.get(ownerId, problemId, version);
        if (saved.strategyFeedback() != null) {
            return feedback(saved.strategyFeedback());
        }
        if (saved.decompositionStrategy().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "이 버전의 문제 분해 전략이 비어 있습니다.");
        }
        String problem = problems.strategyFeedbackContext(problemId, saved.problemRevision());
        var claim = versions.claim(ownerId, problemId, version);
        if (claim.existing() != null) {
            return feedback(claim.existing());
        }

        boolean stored = false;
        try {
            var result = chat.strategyFeedback(token, problem, saved.decompositionStrategy());
            if (!result.getStatusCode().is2xxSuccessful()) {
                return result;
            }
            FeedbackReply reply;
            try {
                reply = readFeedback(result.getBody());
            } catch (InvalidFeedback e) {
                String requestId = result.getHeaders().getFirst(REQUEST_ID_HEADER);
                var response = ResponseEntity.status(HttpStatus.BAD_GATEWAY).cacheControl(CacheControl.noStore());
                if (requestId != null) response.header(REQUEST_ID_HEADER, requestId);
                return response.body(new FeedbackError("AI_PROVIDER_ERROR", requestId));
            }
            var reviewed = versions.complete(ownerId, problemId, version, claim.token(), reply.score(), reply.feedback());
            stored = true;
            return feedback(reviewed);
        } finally {
            if (!stored) {
                versions.release(ownerId, problemId, version, claim.token());
            }
        }
    }

    private FeedbackReply readFeedback(byte[] body) {
        if (body != null) {
            try {
                var reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
                var envelope = reader.readTree(body);
                var output = envelope.path("content").stringValue(null);
                if (output == null) throw new InvalidFeedback();
                var node = reader.readTree(output);
                var score = node.path("score");
                String text = node.path("feedback").stringValue(null);
                if (node.isObject() && node.size() == 2 && score.isIntegralNumber()
                        && score.canConvertToInt() && score.intValue() >= 0
                        && score.intValue() <= 100 && text != null && !text.isBlank() && text.indexOf('\0') < 0
                        && StandardCharsets.UTF_8.newEncoder().canEncode(text)
                        && text.codePointCount(0, text.length()) <= 2000) {
                    return new FeedbackReply(score.intValue(), text.strip());
                }
            } catch (JacksonException ignored) {
                // 공급자의 응답은 오류에 포함하지 않는다.
            }
        }
        throw new InvalidFeedback();
    }

    private static final class InvalidFeedback extends RuntimeException {}

    private record FeedbackError(String code, String requestId) {}

    private static ResponseEntity<SolutionVersionService.StrategyFeedback> feedback(
            SolutionVersionService.StrategyFeedback feedback) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(feedback);
    }

    private record FeedbackReply(int score, String feedback) {}
}
