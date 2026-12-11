package com.judgex.web;

import com.judgex.auth.AuthFilter;
import com.judgex.auth.UserPrincipal;
import com.judgex.common.ApiException;
import com.judgex.redis.ProblemCacheService;
import com.judgex.repo.ProblemMapper;
import com.judgex.web.dto.Dto;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Optional;

@RestController
@RequestMapping("/api/problems")
public class ProblemController {

    private final ProblemMapper problems;
    private final ProblemCacheService cache;

    public ProblemController(ProblemMapper problems, ProblemCacheService cache) {
        this.problems = problems;
        this.cache = cache;
    }

    @GetMapping
    public List<Dto.ProblemSummary> list(@RequestAttribute(AuthFilter.USER_ATTR) UserPrincipal user) {
        // Public and admin lists are cached separately: an admin list contains drafts that
        // a normal user must never receive.
        return cache.problemList(user.isAdmin(), () -> problems.summaries(user.isAdmin()));
    }

    @GetMapping("/{id}")
    public Dto.ProblemDetail detail(@PathVariable long id,
                                    @RequestAttribute(AuthFilter.USER_ATTR) UserPrincipal user) {
        return problemDetail(problems.find(id), user);
    }

    @GetMapping("/slug/{slug}")
    public Dto.ProblemDetail bySlug(@PathVariable String slug,
                                    @RequestAttribute(AuthFilter.USER_ATTR) UserPrincipal user) {
        return problemDetail(problems.findBySlug(slug), user);
    }

    private Dto.ProblemDetail problemDetail(Optional<Dto.ProblemSummary> problem, UserPrincipal user) {
        Dto.ProblemSummary summary = problem.filter(p -> p.published() || user.isAdmin())
                .orElseThrow(() -> ApiException.notFound("problem"));
        return new Dto.ProblemDetail(summary, problems.statement(summary.id()),
                problems.cases(summary.id(), user.isAdmin()));
    }
}
