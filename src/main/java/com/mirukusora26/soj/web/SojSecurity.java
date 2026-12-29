package com.mirukusora26.soj.web;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.util.matcher.RequestMatcher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import static org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher.pathPattern;

@Configuration(proxyBeanMethods = false)
class SojSecurity {
    @Bean
    SecurityFilterChain applicationSecurity(HttpSecurity http,
            @Value("${SBE_DOCS_SOURCE_TOKEN:}") String docsToken) throws Exception {
        RequestMatcher[] writes = {
                pathPattern(HttpMethod.POST, "/teaching/groups"),
                pathPattern(HttpMethod.POST, "/teaching/groups/{id}/invitations"),
                pathPattern(HttpMethod.POST, "/exams/invitations/accept"),
                pathPattern(HttpMethod.POST, "/teaching/exams"),
                pathPattern(HttpMethod.POST, "/teaching/exams/{id}/publish"),
                pathPattern(HttpMethod.POST, "/teaching/exams/{id}/adjustments"),
                pathPattern(HttpMethod.POST, "/teaching/exams/{id}/close"),
                pathPattern(HttpMethod.PUT, "/teaching/exams/{id}/release"),
                pathPattern(HttpMethod.POST, "/teaching/exams/{id}/submissions/{submissionId}/rejudge"),
                pathPattern(HttpMethod.POST, "/exams/{id}/enter"),
                pathPattern(HttpMethod.POST, "/exams/{id}/submissions"),
                pathPattern(HttpMethod.POST, "/submissions"),
                pathPattern(HttpMethod.POST, "/problems/{id}/my-test-cases"),
                pathPattern(HttpMethod.DELETE, "/problems/{id}/my-test-cases/{caseId}"),
                pathPattern(HttpMethod.POST, "/chat/ai-folders/0/sessions/{problemId}"),
                pathPattern(HttpMethod.POST, "/chat/ai-folders/0/sessions/{problemId}/ai-turns"),
                pathPattern(HttpMethod.POST, "/problems/{problemId}/solution-versions/{version}/strategy-feedback"),
                pathPattern(HttpMethod.POST, "/admin/submissions/{id}/rejudge"),
                pathPattern(HttpMethod.POST, "/admin/problems"),
                pathPattern(HttpMethod.POST, "/admin/problems/{id}/revisions"),
                pathPattern(HttpMethod.PUT, "/admin/problems/{id}/publish")
        };
        byte[] expectedDocsToken = docsToken.isBlank() ? new byte[0] : docsToken.getBytes(StandardCharsets.UTF_8);

        // 보호된 경로의 컨트롤러는 코어에 Bearer 위임을 확인하며 쿠키 세션을 사용하지 않는다.
        return http
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.ignoringRequestMatchers(writes))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(pathPattern(HttpMethod.GET, "/v3/api-docs"))
                        .access((authentication, context) -> new AuthorizationDecision(
                                hasDocsToken(context.getRequest(), expectedDocsToken)))
                        .requestMatchers(writes).permitAll()
                        .requestMatchers(
                                pathPattern(HttpMethod.GET, "/exams.html"),
                                pathPattern(HttpMethod.GET, "/exams.css"),
                                pathPattern(HttpMethod.GET, "/exams.js"),
                                pathPattern(HttpMethod.GET, "/exams"),
                                pathPattern(HttpMethod.GET, "/exams/session"),
                                pathPattern(HttpMethod.GET, "/exams/{id}/grade"),
                                pathPattern(HttpMethod.GET, "/exams/{id}/result"),
                                pathPattern(HttpMethod.GET, "/exams/{id}/submissions"),
                                pathPattern(HttpMethod.GET, "/teaching/directory/{type}"),
                                pathPattern(HttpMethod.GET, "/teaching/groups"),
                                pathPattern(HttpMethod.GET, "/teaching/groups/{id}"),
                                pathPattern(HttpMethod.GET, "/teaching/exams"),
                                pathPattern(HttpMethod.GET, "/teaching/exams/{id}/changes"),
                                pathPattern(HttpMethod.GET, "/teaching/exams/{id}/gradebook"),
                                pathPattern(HttpMethod.GET, "/teaching/exams/{id}/results"),
                                pathPattern(HttpMethod.GET, "/health"),
                                pathPattern(HttpMethod.GET, "/languages"),
                                pathPattern(HttpMethod.GET, "/problems"),
                                pathPattern(HttpMethod.GET, "/problems/recommendations"),
                                pathPattern(HttpMethod.GET, "/problems/{id}"),
                                pathPattern(HttpMethod.GET, "/problems/{id}/my-test-cases"),
                                pathPattern(HttpMethod.GET, "/problems/{id}/my-test-cases/{caseId}"),
                                pathPattern(HttpMethod.GET, "/problems/{problemId}/solution-versions"),
                                pathPattern(HttpMethod.GET, "/problems/{problemId}/solution-versions/{version}"),
                                pathPattern(HttpMethod.GET, "/chat/ai-folders"),
                                pathPattern(HttpMethod.GET, "/chat/ai-folders/0/sessions"),
                                pathPattern(HttpMethod.GET, "/chat/ai-folders/0/sessions/{problemId}/messages"),
                                pathPattern(HttpMethod.GET, "/workspace"),
                                pathPattern(HttpMethod.GET, "/workspace.html"),
                                pathPattern(HttpMethod.GET, "/workspace.css"),
                                pathPattern(HttpMethod.GET, "/workspace.js"),
                                pathPattern(HttpMethod.GET, "/submissions"),
                                pathPattern(HttpMethod.GET, "/submissions/{id}"),
                                pathPattern(HttpMethod.GET, "/submissions/{id}/source"),
                                pathPattern(HttpMethod.GET, "/submissions/{id}/attempts"),
                                pathPattern(HttpMethod.GET, "/submissions/{id}/attempts/{attemptNo}"),
                                pathPattern(HttpMethod.GET, "/admin/problems"),
                                pathPattern(HttpMethod.GET, "/admin/problems/{id}/revisions"),
                                pathPattern(HttpMethod.GET, "/admin/problems/{id}/revisions/{revision}")).permitAll()
                        .anyRequest().denyAll())
                .build();
    }

    /** 코어와 공유한 토큰이 하나만 전달된 경우에 공개 문서 수집을 허용한다. */
    private static boolean hasDocsToken(HttpServletRequest request, byte[] expected) {
        if (expected.length == 0) return false;
        var headers = request.getHeaders("X-SBE-Docs-Token");
        if (!headers.hasMoreElements()) return false;
        String token = headers.nextElement();
        return !headers.hasMoreElements() && !token.contains(",")
                && MessageDigest.isEqual(expected, token.getBytes(StandardCharsets.UTF_8));
    }
}
