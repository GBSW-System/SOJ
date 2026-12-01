package com.mirukusora26.soj.problem;

import static com.mirukusora26.soj.problem.ProblemModels.*;

import com.mirukusora26.sbe.starter.CoreDelegationClient;
import com.mirukusora26.soj.web.JsonRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

@RestController
final class ProblemController {
    private static final String MANAGE_SCOPE = "oj.manage";
    private static final int MAX_PROBLEM_BODY_BYTES = 8 * 1024 * 1024;
    private static final int MAX_PUBLISH_BODY_BYTES = 4096;

    private final ProblemService problems;
    private final CoreDelegationClient core;
    private final ObjectMapper mapper;

    ProblemController(ProblemService problems, CoreDelegationClient core, ObjectMapper mapper) {
        this.problems = problems;
        this.core = core;
        this.mapper = mapper;
    }

    @GetMapping("/languages")
    List<Language> languages() {
        return problems.languages();
    }

    @GetMapping("/problems")
    ProblemPage listProblems(@RequestParam(required = false) Long beforeId,
            @RequestParam(defaultValue = "25") int limit) {
        return problems.listPublished(beforeId, limit);
    }

    @GetMapping("/problems/{id}")
    ProblemDetail getProblem(@PathVariable long id) {
        return problems.getPublished(id);
    }

    @GetMapping("/admin/problems")
    AdminProblemPage listAdminProblems(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            @RequestParam(required = false) Long beforeId, @RequestParam(defaultValue = "25") int limit) {
        core.requireUser(token, MANAGE_SCOPE);
        return problems.listAll(beforeId, limit);
    }

    @GetMapping("/admin/problems/{id}/revisions")
    RevisionPage listRevisions(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            @PathVariable long id, @RequestParam(required = false) Integer beforeRevision,
            @RequestParam(defaultValue = "25") int limit) {
        core.requireUser(token, MANAGE_SCOPE);
        return problems.listRevisions(id, beforeRevision, limit);
    }

    @GetMapping("/admin/problems/{id}/revisions/{revision}")
    AdminRevision getRevision(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            @PathVariable long id, @PathVariable int revision) {
        core.requireUser(token, MANAGE_SCOPE);
        return problems.getRevision(id, revision);
    }

    @PostMapping(path = "/admin/problems", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    RevisionUpdated create(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            HttpServletRequest request) throws IOException {
        long userId = core.requireUser(token, MANAGE_SCOPE);
        var input = JsonRequest.read(mapper, request.getInputStream(), MAX_PROBLEM_BODY_BYTES, CreateInput.class);
        return problems.create(userId, input);
    }

    @PostMapping(path = "/admin/problems/{id}/revisions", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    RevisionUpdated append(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            @PathVariable long id, HttpServletRequest request) throws IOException {
        long userId = core.requireUser(token, MANAGE_SCOPE);
        var input = JsonRequest.read(mapper, request.getInputStream(), MAX_PROBLEM_BODY_BYTES, RevisionInput.class);
        return problems.append(userId, id, input);
    }

    @PutMapping(path = "/admin/problems/{id}/publish", consumes = MediaType.APPLICATION_JSON_VALUE)
    RevisionUpdated publish(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            @PathVariable long id, HttpServletRequest request) throws IOException {
        core.requireUser(token, MANAGE_SCOPE);
        var input = JsonRequest.read(mapper, request.getInputStream(), MAX_PUBLISH_BODY_BYTES, PublishInput.class);
        return problems.publish(id, input);
    }
}
