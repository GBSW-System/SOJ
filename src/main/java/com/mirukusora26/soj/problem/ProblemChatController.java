package com.mirukusora26.soj.problem;

import com.mirukusora26.sbe.starter.CoreDelegationClient;
import com.mirukusora26.soj.submission.SolutionVersionService;
import com.mirukusora26.soj.web.JsonRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static com.mirukusora26.soj.problem.SojChatClient.MAX_SOURCE_BYTES;
import static com.mirukusora26.soj.problem.SojChatClient.MAX_STRATEGY_BYTES;
import static com.mirukusora26.soj.problem.SojChatClient.SELF_SCOPE;

@RestController
@RequestMapping("/chat/ai-folders")
class ProblemChatController {
    private static final String PROBLEM_SESSIONS = "/0/sessions";
    private static final String PROBLEM_SESSION = PROBLEM_SESSIONS + "/{problemId}";
    private static final int MAX_TURN_BODY_BYTES = 6 * (MAX_STRATEGY_BYTES + MAX_SOURCE_BYTES) + 64 * 1024;

    private final ProblemService problems;
    private final CoreDelegationClient delegations;
    private final SojChatClient chat;
    private final SolutionVersionService versions;
    private final ObjectMapper mapper;

    ProblemChatController(ProblemService problems, CoreDelegationClient delegations,
                          SojChatClient chat, SolutionVersionService versions, ObjectMapper mapper) {
        this.problems = problems;
        this.delegations = delegations;
        this.chat = chat;
        this.versions = versions;
        this.mapper = mapper;
    }

    record Folder(long id, String title) {}
    record Folders(List<Folder> folders) {}
    private record TurnRequest(JsonNode content, JsonNode allowExternalProcessing, JsonNode solutionVersion,
                               JsonNode decompositionStrategy, JsonNode sourceCode) {}

    @GetMapping
    ResponseEntity<Folders> folders(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token) {
        delegations.requireUser(token, SELF_SCOPE);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Folders(List.of(new Folder(SojChatClient.FOLDER_ID, SojChatClient.FOLDER_TITLE))));
    }

    @GetMapping(PROBLEM_SESSIONS)
    ResponseEntity<byte[]> sessions(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            @RequestParam(required = false) Long beforeId, @RequestParam(required = false) Integer limit) {
        return chat.list(token, beforeId, limit);
    }

    @PostMapping(PROBLEM_SESSION)
    ResponseEntity<byte[]> open(@PathVariable long problemId,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token) {
        problems.requirePublished(problemId);
        return chat.open(token, problemId);
    }

    @GetMapping(PROBLEM_SESSION + "/messages")
    ResponseEntity<byte[]> messages(@PathVariable long problemId,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            @RequestParam(required = false) Long beforeId, @RequestParam(required = false) Long afterId,
            @RequestParam(required = false) Integer limit) {
        problems.requirePublished(problemId);
        return chat.messages(token, problemId, beforeId, afterId, limit);
    }

    @PostMapping(path = PROBLEM_SESSION + "/ai-turns", consumes = {"application/json", "application/*+json"})
    ResponseEntity<byte[]> turn(@PathVariable long problemId,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            HttpServletRequest request) throws IOException {
        problems.requirePublished(problemId);
        var input = JsonRequest.read(mapper, request.getInputStream(), MAX_TURN_BODY_BYTES, TurnRequest.class);
        var consent = input.allowExternalProcessing();
        if (consent == null || !consent.isBoolean() || !consent.booleanValue()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "AI 제공자에 대화 전송을 동의해야 합니다.");
        }
        if (input.content() == null || !input.content().isString()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "질문을 문자열로 입력하세요.");
        }
        var version = input.solutionVersion();
        if (version != null && !version.isNull()) {
            if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() < 1
                    || provided(input.decompositionStrategy()) || provided(input.sourceCode())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "버전 또는 초안 자료를 하나만 선택하세요.");
            }
            long ownerId = delegations.requireUser(token, SELF_SCOPE);
            var saved = versions.get(ownerId, problemId, version.intValue());
            return chat.turn(token, problemId, input.content().stringValue(), true,
                    saved.decompositionStrategy(), saved.sourceCode());
        }
        String strategy = draftText(input.decompositionStrategy(), MAX_STRATEGY_BYTES, "문제 분해 전략");
        String source = draftText(input.sourceCode(), MAX_SOURCE_BYTES, "소스 코드");
        return chat.turn(token, problemId, input.content().stringValue(), true, strategy, source);
    }

    private static boolean provided(JsonNode value) {
        return value != null && !value.isNull();
    }

    private static String draftText(JsonNode value, int maxBytes, String field) {
        if (!provided(value)) {
            return "";
        }
        String text = value.stringValue(null);
        ProblemService.validateText(text, maxBytes, true, field);
        return text;
    }
}
