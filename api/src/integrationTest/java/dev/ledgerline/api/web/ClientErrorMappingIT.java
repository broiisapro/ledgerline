package dev.ledgerline.api.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import org.apache.tomcat.util.http.InvalidParameterException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.multipart.MultipartException;

/**
 * The framework's client-error paths through {@link GlobalExceptionHandler}: a request the API cannot
 * read is a 4xx problem document, never a 500. Schemathesis found the media-type one (FR-1.27); the
 * parameter-type case is the same class of bug on the query string.
 */
@AutoConfigureMockMvc
class ClientErrorMappingIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Test
    void anUnsupportedContentTypeIs415() throws Exception {
        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("{\"email\":\"nobody@ledgerline.test\",\"password\":\"whatever\"}"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(415))
                .andExpect(jsonPath("$.code").value("invalid_request"));
    }

    @Test
    void aMalformedMultipartRequestMapsTo400() {
        // The servlet container parses multipart before Spring's handler mapping, so MockMvc never
        // throws here; the fuzzer hits it on the real stack. This asserts the advice's mapping.
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE, "req_malformed_multipart");

        var problem = new GlobalExceptionHandler().malformedMultipart(
                new MultipartException("no multipart boundary"), request);

        assertEquals(400, problem.getStatus());
        assertEquals("invalid_request", problem.getProperties().get("code"));
    }

    @Test
    void aMalformedQueryStringMapsTo400() {
        // Tomcat throws at the first parameter read; MockMvc's request does not, so the fuzzer is
        // the end-to-end evidence and this asserts the advice's mapping.
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE, "req_malformed_query");

        var problem = new GlobalExceptionHandler().malformedQueryString(
                new InvalidParameterException("Invalid chunk"), request);

        assertEquals(400, problem.getStatus());
        assertEquals("invalid_request", problem.getProperties().get("code"));
    }

    @Test
    void aQueryParameterOfTheWrongTypeIs400() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        mockMvc.perform(get("/v1/ledger/accounts").param("limit", "not-a-number")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("invalid_request"));
    }
}
