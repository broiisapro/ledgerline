package dev.ledgerline.api.web.rails;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.api.rails.MoneyRequestException;
import org.junit.jupiter.api.Test;
import org.springframework.http.ProblemDetail;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class MoneyRequestExceptionHandlerTest {

    @Test
    void aRailThatDoesNotAnswerIsNamedAndTheCallCanBeRepeated() {
        MockHttpServletResponse response = new MockHttpServletResponse();

        ProblemDetail problem = new MoneyRequestExceptionHandler().moneyRequest(
                MoneyRequestException.railUnavailable(null), new MockHttpServletRequest(), response);

        assertThat(problem.getStatus()).isEqualTo(503);
        assertThat(problem.getProperties()).containsEntry("code", "rail_unavailable");
        assertThat(problem.getType()).hasToString("https://ledgerline.test/problems/rail_unavailable");
        assertThat(response.getHeader("Retry-After")).isEqualTo("1");
    }
}
