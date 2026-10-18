package dev.ledgerline.api.auth;

import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Dashboard-only API key management (FR-1.22): create, list, roll and revoke.
 *
 * <p>Session-only by construction: {@link SecurityConfig} requires the {@code SESSION} authority
 * here, so a bearer key cannot manage keys. All four endpoints are contract-validated in the tests,
 * and the plaintext secret is returned exactly once, from the call that minted it.
 */
@RestController
@RequestMapping("/v1/api_keys")
public class ApiKeysController {

    private final ApiKeyService apiKeys;
    private final CurrentMerchant currentMerchant;

    public ApiKeysController(ApiKeyService apiKeys, CurrentMerchant currentMerchant) {
        this.apiKeys = apiKeys;
        this.currentMerchant = currentMerchant;
    }

    /** {@code POST /v1/api_keys}; 201 with the secret, which is never shown again. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiKeyResponse create(@Valid @RequestBody CreateApiKeyRequest request) {
        return ApiKeyResponse.from(apiKeys.issue(currentMerchant.require(), request.name()));
    }

    /** {@code GET /v1/api_keys}; newest first, cursor-paged, prefixes only. */
    @GetMapping
    public ApiKeyListResponse list(@RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        Page<ApiKeyView> page = apiKeys.list(currentMerchant.require(), cursor, limit);
        List<ApiKeyResponse> data = page.items().stream().map(ApiKeyResponse::from).toList();
        return new ApiKeyListResponse(data, page.next().map(Cursor::value).orElse(null));
    }

    /** {@code POST /v1/api_keys/{id}/roll}; the new secret is shown once and the old one stops working. */
    @PostMapping("/{id}/roll")
    public ApiKeyResponse roll(@PathVariable String id) {
        return ApiKeyResponse.from(apiKeys.roll(currentMerchant.require(), id));
    }

    /** {@code POST /v1/api_keys/{id}/revoke}; the key stops working immediately. */
    @PostMapping("/{id}/revoke")
    public ApiKeyResponse revoke(@PathVariable String id) {
        return ApiKeyResponse.from(apiKeys.revoke(currentMerchant.require(), id));
    }

    /** The contract's {@code CreateApiKeyRequest}. */
    public record CreateApiKeyRequest(@NotBlank @Size(max = 100) String name) {
    }

    /** The contract's {@code ApiKeyList}; {@code next_cursor} is null on the last page. */
    public record ApiKeyListResponse(List<ApiKeyResponse> data, String nextCursor) {
    }
}
