package com.mirukusora26.soj.problem;

import com.mirukusora26.sbe.starter.CoreDelegationClient;
import com.mirukusora26.soj.web.JsonRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/problems/{id}/my-test-cases")
final class PersonalTestCaseController {
    private static final String SELF_SCOPE = "oj.self";
    // 1바이트인 문자를 여섯 글자의 JSON 유니코드 이스케이프로 전송하는 경우까지 허용한다.
    private static final int MAX_BODY_BYTES = 12 * PersonalTestCaseService.MAX_TEXT_BYTES + 4096;

    private final CoreDelegationClient core;
    private final ObjectMapper mapper;
    private final PersonalTestCaseService cases;

    PersonalTestCaseController(CoreDelegationClient core, ObjectMapper mapper, PersonalTestCaseService cases) {
        this.core = core;
        this.mapper = mapper;
        this.cases = cases;
    }

    @GetMapping
    PersonalTestCaseService.Page list(@PathVariable long id,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            @RequestParam(required = false) Long beforeId, @RequestParam(defaultValue = "25") int limit) {
        return cases.list(core.requireUser(token, SELF_SCOPE), id, beforeId, limit);
    }

    @PostMapping(consumes = {"application/json", "application/*+json"})
    ResponseEntity<PersonalTestCaseService.Detail> create(@PathVariable long id,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            HttpServletRequest http) throws IOException {
        long owner = core.requireUser(token, SELF_SCOPE);
        var input = JsonRequest.read(mapper, http.getInputStream(), MAX_BODY_BYTES, PersonalTestCaseService.Input.class);
        var created = cases.create(owner, id, input);
        var location = URI.create(http.getContextPath() + "/problems/" + id + "/my-test-cases/" + created.id());
        return ResponseEntity.created(location).body(created);
    }

    @GetMapping("/{caseId}")
    PersonalTestCaseService.Detail get(@PathVariable long id, @PathVariable long caseId,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token) {
        return cases.get(core.requireUser(token, SELF_SCOPE), id, caseId);
    }

    @DeleteMapping("/{caseId}")
    ResponseEntity<Void> delete(@PathVariable long id, @PathVariable long caseId,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token) {
        cases.delete(core.requireUser(token, SELF_SCOPE), id, caseId);
        return ResponseEntity.noContent().build();
    }
}
