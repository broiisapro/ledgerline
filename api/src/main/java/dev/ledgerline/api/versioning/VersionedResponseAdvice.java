package dev.ledgerline.api.versioning;

import dev.ledgerline.api.auth.CurrentMerchant;
import java.lang.reflect.Method;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Renders every {@code /v1} response at the request's API version (FR-1.21): controllers return
 * canonical (LATEST) objects and this advice applies the {@link ApiVersionRenderer} chain down to
 * {@link CurrentMerchant#apiVersion()} before the body is written.
 *
 * <p>Only {@code /v1} paths of {@code dev.ledgerline} controllers are touched: problem+json bodies
 * (errors are version-independent), the published docs and actuator are left exactly as they are.
 * A request already at LATEST is returned untouched, so the common path costs nothing.
 *
 * <p><strong>Ordering with the idempotency filter (decision K12):</strong> the transformation
 * happens inside the MVC layer, before the response is written, so agent-c's filter must capture
 * the bytes <em>after</em> this advice has run (it wraps the request and records the rendered
 * response). The stored replay is therefore already at the request's API version.
 */
@ControllerAdvice
public class VersionedResponseAdvice implements ResponseBodyAdvice<Object> {

    private final ApiVersionRenderer renderer;
    private final CurrentMerchant currentMerchant;
    private final ObjectMapper json;

    public VersionedResponseAdvice(ApiVersionRenderer renderer, CurrentMerchant currentMerchant, ObjectMapper json) {
        this.renderer = renderer;
        this.currentMerchant = currentMerchant;
        this.json = json;
    }

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        Method method = returnType.getMethod();
        return method != null
                && method.getDeclaringClass().getPackageName().startsWith("dev.ledgerline")
                && converterType.getName().contains("Jackson");
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
            Class<? extends HttpMessageConverter<?>> converterType, ServerHttpRequest request,
            ServerHttpResponse response) {
        if (body == null || body instanceof ProblemDetail) {
            return body;
        }
        if (!request.getURI().getPath().startsWith("/v1/")
                || !MediaType.APPLICATION_JSON.isCompatibleWith(selectedContentType)) {
            return body;
        }

        ApiVersion target = currentMerchant.apiVersion();
        if (target.equals(ApiVersion.LATEST)) {
            return body;
        }

        JsonNode canonical = json.valueToTree(body);
        return renderer.render(objectType(returnType), canonical, target);
    }

    /** The contract's schema name, best effort from the declared return type. */
    private static String objectType(MethodParameter returnType) {
        Class<?> type = returnType.getParameterType();
        return type.getSimpleName();
    }
}
