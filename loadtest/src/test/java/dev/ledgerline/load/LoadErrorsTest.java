package dev.ledgerline.load;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LoadErrorsTest {

    @Test
    void aTwoHundredOneIsTheExpectedSuccessAndIsNotCounted() {
        LoadErrors errors = new LoadErrors();

        errors.record("201", "{\"id\":\"je_1\"}");
        errors.record("201", null);

        assertEquals(0, errors.total());
        assertEquals("LOAD ERRORS: none", errors.line());
    }

    @Test
    void classifiesByStatusAndProblemCodeAndCountsRepeats() {
        LoadErrors errors = new LoadErrors();

        errors.record("422", problem("insufficient_funds", "account below its overdraft limit"));
        errors.record("422", problem("insufficient_funds", "account below its overdraft limit"));
        errors.record("503", problem("concurrency_conflict", "every attempt conflicted"));
        errors.record("409", problem("idempotency_request_in_progress", "still processing"));

        assertEquals(4, errors.total());
        assertEquals("LOAD ERRORS: 422/insufficient_funds=2 409/idempotency_request_in_progress=1 "
                + "503/concurrency_conflict=1", errors.line());
        assertEquals(List.of(
                Map.entry("422/insufficient_funds", 2L),
                Map.entry("409/idempotency_request_in_progress", 1L),
                Map.entry("503/concurrency_conflict", 1L)), errors.entries());
    }

    @Test
    void aResponseWithoutAStatusIsNoResponseAndOneWithoutACodeIsNoCode() {
        LoadErrors errors = new LoadErrors();

        errors.record(null, null);
        errors.record("", null);
        errors.record("500", "<html>proxy error</html>");
        errors.record("404", "{\"code\":\"\"}");

        assertEquals(4, errors.total());
        assertEquals("LOAD ERRORS: 000/no_response=2 404/no_code=1 500/no_code=1", errors.line());
    }

    @Test
    void extractsTheProblemCodeRegardlessOfTheOtherMembersAndTheirOrder() {
        assertEquals("insufficient_funds", LoadErrors.problemCode(
                "{\"type\":\"https://ledgerline.test/problems/insufficient_funds\",\"title\":\"Insufficient funds\","
                        + "\"status\":422,\"detail\":\"no\",\"code\":\"insufficient_funds\",\"request_id\":\"req_1\"}")
                .orElseThrow());
        assertEquals("idempotency_key_reused", LoadErrors.problemCode("{\"code\":\"idempotency_key_reused\"}")
                .orElseThrow());
        assertTrue(LoadErrors.problemCode(null).isEmpty());
        assertTrue(LoadErrors.problemCode("not json").isEmpty());
    }

    @Test
    void writesCountsAndATotalThatAConsumerCanReadWithoutSumming() {
        LoadErrors errors = new LoadErrors();
        errors.record("422", problem("insufficient_funds", "x"));
        errors.record("422", problem("insufficient_funds", "x"));
        errors.record("503", problem("concurrency_conflict", "x"));

        String json = errors.toJson();

        assertTrue(json.contains("\"total\": 3"), json);
        assertTrue(json.contains(
                "{\"status\": \"422\", \"code\": \"insufficient_funds\", \"count\": 2}"), json);
        assertTrue(json.contains(
                "{\"status\": \"503\", \"code\": \"concurrency_conflict\", \"count\": 1}"), json);
        assertFalse(json.contains("201"), json);
    }

    @Test
    void writesAnEmptyReportAsAnEmptyArray() {
        String json = new LoadErrors().toJson();

        assertTrue(json.contains("\"total\": 0"), json);
        assertTrue(json.contains("\"errors\": []"), json);
    }

    private static String problem(String code, String detail) {
        return "{\"type\":\"https://ledgerline.test/problems/" + code + "\",\"title\":\""
                + code + "\",\"status\":503,\"detail\":\"" + detail
                + "\",\"code\":\"" + code + "\",\"request_id\":\"req_x\"}";
    }
}
