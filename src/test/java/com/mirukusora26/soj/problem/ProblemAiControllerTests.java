package com.mirukusora26.soj.problem;

import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.mirukusora26.sbe.starter.CoreDelegationClient;
import com.mirukusora26.soj.submission.SolutionVersionService;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class ProblemAiControllerTests {
    private static final String BEARER = "Bearer test-delegation";
    private static final String ROOT = "/chat/ai-folders";
    private static final String SESSION = ROOT + "/0/sessions/7";
    private static final String FEEDBACK = "/problems/7/solution-versions/2/strategy-feedback";
    private static final OffsetDateTime SAVED_AT = OffsetDateTime.parse("2026-01-01T00:00:00Z");

    private final ProblemService problem = mock(ProblemService.class);
    private final CoreDelegationClient accounts = mock(CoreDelegationClient.class);
    private final SojChatClient chat = mock(SojChatClient.class);
    private final SolutionVersionService versions = mock(SolutionVersionService.class);
    private MockMvc api;

    @BeforeEach
    void setUp() {
        var mapper = JsonMapper.builder().build();
        api = MockMvcBuilders.standaloneSetup(new ProblemChatController(problem, accounts, chat, versions, mapper),
                new StrategyFeedbackController(problem, accounts, chat, versions, mapper)).build();
        when(accounts.requireUser(BEARER, "oj.self")).thenReturn(42L);
        when(accounts.requireUser(null, "oj.self")).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    }

    @Test
    void folderZeroRequiresDelegationAndUnpublishedProblemNeverOpens() throws Exception {
        api.perform(get(ROOT)).andExpect(status().isUnauthorized());
        api.perform(get(ROOT).header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.folders[0].id").value(0));
        org.mockito.Mockito.doThrow(new ResponseStatusException(HttpStatus.NOT_FOUND)).when(problem).requirePublished(7);
        api.perform(post(SESSION).header(HttpHeaders.AUTHORIZATION, BEARER)).andExpect(status().isNotFound());
        verifyNoInteractions(chat);
    }

    @Test
    void questionAttachesDraftOrOwnedVersionWithTheSameProblemChatId() throws Exception {
        when(versions.get(42, 7, 2)).thenReturn(solution(null));
        when(chat.turn(BEARER, 7, "draft", true, "draft plan", "draft code")).thenReturn(json(201, "{}"));
        when(chat.turn(BEARER, 7, "saved", true, "stored plan", "stored code")).thenReturn(json(201, "{}"));
        ask("""
                {"content":"draft","allowExternalProcessing":true,"decompositionStrategy":"draft plan","sourceCode":"draft code"}
                """).andExpect(status().isCreated());
        ask("""
                {"content":"saved","allowExternalProcessing":true,"solutionVersion":2}
                """).andExpect(status().isCreated());
        verify(versions).get(42, 7, 2);
        verify(chat).turn(BEARER, 7, "draft", true, "draft plan", "draft code");
        verify(chat).turn(BEARER, 7, "saved", true, "stored plan", "stored code");
    }

    @Test
    void absentLiteralConsentAndAmbiguousContextNeverReachCore() throws Exception {
        ask("""
                {"content":"질문","allowExternalProcessing":"true","solutionVersion":2}
                """).andExpect(status().isBadRequest());
        ask("""
                {"content":"질문","allowExternalProcessing":true,"solutionVersion":2,"sourceCode":"code"}
                """).andExpect(status().isBadRequest());
        review("""
                {"allowExternalProcessing":false}
                """).andExpect(status().isBadRequest());
        verifyNoInteractions(chat, versions);
    }

    @Test
    void feedbackUsesSubmissionProblemRevisionAndStoresScoreOutsideChat() throws Exception {
        UUID lease = UUID.randomUUID();
        var result = new SolutionVersionService.StrategyFeedback(72, "경계값을 추가하세요.", SAVED_AT);
        when(versions.get(42, 7, 2)).thenReturn(solution(null));
        when(versions.claim(42, 7, 2)).thenReturn(new SolutionVersionService.Claim(lease, null));
        when(problem.strategyFeedbackContext(7, 3)).thenReturn("original problem statement");
        when(chat.strategyFeedback(BEARER, "original problem statement", "stored plan"))
                .thenReturn(json(200, """
                        {"content":"{\\"score\\":72,\\"feedback\\":\\"경계값을 추가하세요.\\"}"}
                        """));
        when(versions.complete(42, 7, 2, lease, 72, result.feedback())).thenReturn(result);

        review("""
                {"allowExternalProcessing":true}
                """).andExpect(status().isOk()).andExpect(jsonPath("$.score").value(72));
        verify(versions).complete(42, 7, 2, lease, 72, result.feedback());
        verify(chat, never()).turn(anyString(), anyLong(), anyString(), anyBoolean(), anyString(), anyString());
        verify(versions, never()).release(42, 7, 2, lease);
    }

    @Test
    void incorrectProviderScoreReleasesClaimWithoutSaving() throws Exception {
        UUID lease = UUID.randomUUID();
        when(versions.get(42, 7, 2)).thenReturn(solution(null));
        when(versions.claim(42, 7, 2)).thenReturn(new SolutionVersionService.Claim(lease, null));
        when(problem.strategyFeedbackContext(7, 3)).thenReturn("statement");
        when(chat.strategyFeedback(BEARER, "statement", "stored plan"))
                .thenReturn(ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                        .header("X-Request-ID", "test-trace-id")
                        .body("""
                                {"content":"{\"score\":101,\"feedback\":\"not a valid score\"}"}
                                """.getBytes(StandardCharsets.UTF_8)));

        review("""
                {"allowExternalProcessing":true}
                """).andExpect(status().isBadGateway())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string("X-Request-ID", "test-trace-id"))
                .andExpect(jsonPath("$.code").value("AI_PROVIDER_ERROR"))
                .andExpect(jsonPath("$.requestId").value("test-trace-id"));
        verify(versions).release(42, 7, 2, lease);
    }

    private org.springframework.test.web.servlet.ResultActions ask(String body) throws Exception {
        return api.perform(post(SESSION + "/ai-turns").header(HttpHeaders.AUTHORIZATION, BEARER)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private org.springframework.test.web.servlet.ResultActions review(String body) throws Exception {
        return api.perform(post(FEEDBACK).header(HttpHeaders.AUTHORIZATION, BEARER)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static SolutionVersionService.Detail solution(SolutionVersionService.StrategyFeedback feedback) {
        return new SolutionVersionService.Detail(2, 17, 7, 3, "PY3", "stored plan", "stored code", SAVED_AT, feedback);
    }

    private static ResponseEntity<byte[]> json(int status, String body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(body.getBytes(StandardCharsets.UTF_8));
    }
}
