package com.mirukusora26.soj.web;

import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.util.matcher.RequestMatcher;

import static org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher.pathPattern;

@Configuration(proxyBeanMethods = false)
class SojSecurity {
    @Bean
    SecurityFilterChain applicationSecurity(HttpSecurity http) throws Exception {
        RequestMatcher[] writes = {
                pathPattern(HttpMethod.POST, "/submissions"),
                pathPattern(HttpMethod.POST, "/problems/{id}/my-test-cases"),
                pathPattern(HttpMethod.DELETE, "/problems/{id}/my-test-cases/{caseId}"),
                pathPattern(HttpMethod.POST, "/admin/submissions/{id}/rejudge"),
                pathPattern(HttpMethod.POST, "/admin/problems"),
                pathPattern(HttpMethod.POST, "/admin/problems/{id}/revisions"),
                pathPattern(HttpMethod.PUT, "/admin/problems/{id}/publish")
        };

        // 보호된 경로의 컨트롤러는 코어에 Bearer 위임을 확인하며 쿠키 세션을 사용하지 않는다.
        return http
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.ignoringRequestMatchers(writes))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(writes).permitAll()
                        .requestMatchers(
                                pathPattern(HttpMethod.GET, "/health"),
                                pathPattern(HttpMethod.GET, "/languages"),
                                pathPattern(HttpMethod.GET, "/problems"),
                                pathPattern(HttpMethod.GET, "/problems/{id}"),
                                pathPattern(HttpMethod.GET, "/problems/{id}/my-test-cases"),
                                pathPattern(HttpMethod.GET, "/problems/{id}/my-test-cases/{caseId}"),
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
}
