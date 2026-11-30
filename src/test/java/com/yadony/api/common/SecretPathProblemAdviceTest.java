package com.yadony.api.common;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

class SecretPathProblemAdviceTest {

    @Test
    void token_segment_never_reaches_the_problem_instance() {
        String token = "A".repeat(43);
        for (String path : new String[]{"/api/v1/company/invite-links/by-token/" + token,
                "/api/v1/company/invite-links/by-token/" + token + "/accept"}) {
            ProblemDetail p = ProblemDetail.forStatus(HttpStatus.GONE);
            p.setInstance(URI.create(path));
            SecretPathProblemAdvice.hideSecret(p, path);
            assertThat(p.getInstance()).hasToString("/api/v1/company/invite-links/by-token");

            ProblemDetail empty = ProblemDetail.forStatus(HttpStatus.GONE);
            SecretPathProblemAdvice.hideSecret(empty, path);
            assertThat(empty.getInstance()).hasToString("/api/v1/company/invite-links/by-token");
        }
    }

    @Test
    void other_paths_are_left_alone() {
        ProblemDetail p = ProblemDetail.forStatus(HttpStatus.NOT_FOUND);
        p.setInstance(URI.create("/company/invite-links"));
        SecretPathProblemAdvice.hideSecret(p, "/company/invite-links");
        assertThat(p.getInstance()).hasToString("/company/invite-links");

        ProblemDetail none = ProblemDetail.forStatus(HttpStatus.NOT_FOUND);
        SecretPathProblemAdvice.hideSecret(none, "/company/members");
        assertThat(none.getInstance()).isNull();
        SecretPathProblemAdvice.hideSecret(none, null);
        assertThat(none.getInstance()).isNull();
    }
}
