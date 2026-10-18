package dev.ledgerline.api.auth;

/**
 * Spring Security authorities used by the API, so a rule can say "dashboard session only" without
 * inspecting the authentication type.
 */
public final class Authorities {

    /** A request authenticated with a merchant API key. */
    public static final String API_KEY = "API_KEY";

    /** A request authenticated with the {@code ll_session} dashboard cookie. */
    public static final String SESSION = "SESSION";

    private Authorities() {
    }
}
