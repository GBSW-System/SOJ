package com.mirukusora26.soj.problem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mirukusora26.sbe.starter.CoreAiClient;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.json.JsonMapper;

class SojChatClientTests {
    private static final String BEARER = "Bearer test-delegation";
    private final JsonMapper json = JsonMapper.builder().build();
    private final CoreAiClient core = mock(CoreAiClient.class);
    private final SojChatClient client = new SojChatClient(core, json);

    @Test
    void sessionListAndOpenUseThePublicProblemIdAndFolder() {
        var session = """
                {"id":7,"roomId":42,"aiFolderId":31,"title":"문제 7","createdAtUnixSeconds":1}
                """;
        when(core.open(BEARER, "oj.self", 7, "SOJ 문제", "문제 7")).thenReturn(json(HttpStatus.OK, session));
        when(core.list(BEARER, "oj.self", 9L, 1))
                .thenReturn(json(HttpStatus.OK, "{\"sessions\":[" + session + "],\"nextBeforeId\":7}"));

        var opened = json.readTree(client.open(BEARER, 7).getBody());
        assertThat(opened.path("id").longValue()).isEqualTo(7);
        assertThat(opened.path("aiFolderId").longValue()).isZero();
        assertThat(opened.has("roomId")).isFalse();
        assertThat(opened.path("title").stringValue()).isEqualTo("문제 7");
        var page = json.readTree(client.list(BEARER, 9L, 1).getBody());
        assertThat(page.path("sessions").path(0)).isEqualTo(opened);
        assertThat(page.path("nextBeforeId").longValue()).isEqualTo(7);
    }

    @Test
    void messagesUseTheProblemIdAndAttachmentsAreSeparateFromStoredQuestion() {
        when(core.messages(BEARER, "oj.self", 7, 71L, null, 2)).thenReturn(json(HttpStatus.OK, """
                {"messages":[{"id":70,"roomId":42,"content":"질문"}],"nextBeforeId":70,"nextAfterId":null}
                """));
        when(core.turn(eq(BEARER), eq("oj.self"), eq(7L), eq("질문"), eq(true), anyString(), anyString()))
                .thenReturn(json(HttpStatus.CREATED, """
                        {"userMessage":{"id":72,"roomId":42,"content":"질문"},
                         "assistantMessage":{"id":73,"roomId":42,"content":"답변"}}
                        """));

        var messages = json.readTree(client.messages(BEARER, 7, 71L, null, 2).getBody());
        assertThat(messages.path("messages").path(0).path("roomId").longValue()).isEqualTo(7);
        assertThat(messages.path("nextBeforeId").longValue()).isEqualTo(70);
        var reply = client.turn(BEARER, 7, "질문", true, "전략", "print(42)");
        assertThat(reply.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var turn = json.readTree(reply.getBody());
        assertThat(turn.path("userMessage").path("roomId").longValue()).isEqualTo(7);
        assertThat(turn.path("assistantMessage").path("roomId").longValue()).isEqualTo(7);
        var context = ArgumentCaptor.forClass(String.class);
        verify(core).turn(eq(BEARER), eq("oj.self"), eq(7L), eq("질문"), eq(true), context.capture(), anyString());
        assertThat(context.getValue()).isEqualTo("\n\n[문제 분해 전략]\n전략\n\n[소스 코드]\nprint(42)");
    }

    @Test
    void feedbackSendsTheRubricAndCoreFailuresPassThrough() {
        var error = json(HttpStatus.TOO_MANY_REQUESTS, "{\"error\":\"AI_RATE_LIMITED\"}");
        when(core.complete(eq(BEARER), eq("oj.self"), anyString(), anyString(), eq(true))).thenReturn(error);
        assertThat(client.strategyFeedback(BEARER, "본문", "전략")).isSameAs(error);
        var instructions = ArgumentCaptor.forClass(String.class);
        verify(core).complete(eq(BEARER), eq("oj.self"), eq("[문제 설명]\n본문\n\n[문제 분해 전략]\n전략"),
                instructions.capture(), eq(true));
        assertThat(instructions.getValue()).contains("40 points", "30 for", "20 for", "10 for", "\"score\"", "\"feedback\"");
    }

    private static ResponseEntity<byte[]> json(HttpStatus status, String body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(body.getBytes(StandardCharsets.UTF_8));
    }
}
