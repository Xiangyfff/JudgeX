package com.judgex.web;

import com.judgex.auth.UserPrincipal;
import com.judgex.common.ApiException;
import com.judgex.redis.ProblemCacheService;
import com.judgex.repo.ProblemMapper;
import com.judgex.web.dto.Dto;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProblemControllerTest {

    @Test
    void bothDetailRoutesHideDraftFromStudentButAllowAdminPreview() {
        var problems = mock(ProblemMapper.class);
        var controller = new ProblemController(problems, mock(ProblemCacheService.class));
        var student = new UserPrincipal(1, "student", "Student", "USER");
        var admin = new UserPrincipal(2, "admin", "Admin", "ADMIN");
        var draft = new Dto.ProblemSummary(5, "draft", "Draft", "EASY", "",
                1000, 256, false, "STDIN", null, 0, 0, 0);
        var hidden = new Dto.TestCaseView(10, 1, "in", "out", 100, true);
        when(problems.find(5)).thenReturn(Optional.of(draft));
        when(problems.findBySlug("draft")).thenReturn(Optional.of(draft));
        when(problems.statement(5)).thenReturn("Draft statement");
        when(problems.cases(5, true)).thenReturn(List.of(hidden));

        assertThatThrownBy(() -> controller.detail(5, student))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> controller.bySlug("draft", student))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        verify(problems, never()).statement(5);

        var expected = new Dto.ProblemDetail(draft, "Draft statement", List.of(hidden));
        assertThat(controller.detail(5, admin)).isEqualTo(expected);
        assertThat(controller.bySlug("draft", admin)).isEqualTo(expected);
    }
}
