package dev.ledgerline.load;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gives the load-test accounts working balances before the measured window (FR-1.28).
 *
 * <p>The seeded accounts start at zero with a 1e9 overdraft. A transfer credits the
 * {@code to_account}, so the random workload drains each account by a random walk; more
 * importantly, the Schemathesis run uses the same seeded merchant key and can drive accounts to
 * their overdraft limit before the load run starts. A drained account then rejects every transfer
 * into it with {@code 422 insufficient_funds} — the Wave 3 audit's 1.26 % error rate was this
 * class of failure, not a product defect. The load test cannot rely on the fuzzer leaving its
 * accounts alone, so it funds them itself.
 *
 * <p>The funding is one balanced {@code OPENING} entry per chunk of accounts: each account is
 * debited the top-up amount and the merchant's {@code merchant_balance} liability is credited the
 * sum. Every posting raises the available balance of its side, so the entry passes the funds guard
 * and the trial balance stays zero. It runs in the simulation's {@code before()} hook, outside the
 * injection window, and only when the seed's account file is present (the synthetic fallback ids
 * do not exist on the server).
 */
public final class LoadFunding {

    /** The amount each seeded account receives before the run: enough headroom for the whole profile. */
    public static final long DEFAULT_TOP_UP_MINOR = 1_000_000_000L;

    /** {@code EntryValidator.MAX_POSTINGS}; the liability posting takes one slot. */
    public static final int MAX_POSTINGS = 100;

    private static final Pattern ACCOUNT_ID = Pattern.compile("acct_[0-9a-hjkmnp-tv-z]{26}");

    private LoadFunding() {
    }

    /**
     * Tops up every account through balanced opening entries and reports the number of entries.
     * Any non-201 answer is fatal: measuring the profile against unfunded accounts would reduce the
     * run to a tour of the funds guard.
     */
    public static int topUp(String baseUrl, String apiKey, List<String> accounts, long topUpMinor) {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
        Response accountsPage = get(client, base + "/v1/ledger/accounts?currency=CAD&type=LIABILITY&limit=100",
                apiKey);
        if (accountsPage.status() != 200) {
            throw new IllegalStateException("cannot list the load merchant's liability accounts (HTTP "
                    + accountsPage.status() + "): " + accountsPage.body());
        }
        String liability = liabilityId(accountsPage.body(), "merchant_balance")
                .orElseThrow(() -> new IllegalStateException("the load merchant has no merchant_balance "
                        + "liability account; the seed's chart of accounts is incomplete"));
        int entries = 0;
        for (List<String> chunk : chunks(accounts, MAX_POSTINGS - 1)) {
            Response response = post(client, base + "/v1/ledger/entries", apiKey,
                    fundingEntryBody(chunk, liability, topUpMinor));
            if (response.status() != 201) {
                throw new IllegalStateException("load-test funding entry " + (entries + 1) + " failed (HTTP "
                        + response.status() + "): " + response.body());
            }
            entries++;
        }
        System.out.printf(Locale.ROOT, "LOAD FUNDING: %d accounts +%d minor units in %d balanced entries via %s%n",
                accounts.size(), topUpMinor, entries, liability);
        return entries;
    }

    /** The id of the account named {@code name} in a {@code GET /v1/ledger/accounts} response. */
    public static Optional<String> liabilityId(String accountsJson, String name) {
        Matcher ids = ACCOUNT_ID.matcher(accountsJson);
        while (ids.find()) {
            int next = accountsJson.indexOf("\"id\":\"", ids.end());
            String segment = accountsJson.substring(ids.start(), next < 0 ? accountsJson.length() : next);
            if (segment.contains("\"name\":\"" + name + "\"")) {
                return Optional.of(ids.group());
            }
        }
        return Optional.empty();
    }

    /** Splits the accounts into chunks that fit one entry including the liability posting. */
    public static List<List<String>> chunks(List<String> accounts, int accountsPerEntry) {
        if (accountsPerEntry < 1) {
            throw new IllegalArgumentException("an entry needs at least one account posting: " + accountsPerEntry);
        }
        List<List<String>> chunks = new ArrayList<>();
        for (int start = 0; start < accounts.size(); start += accountsPerEntry) {
            chunks.add(List.copyOf(accounts.subList(start, Math.min(accounts.size(), start + accountsPerEntry))));
        }
        return List.copyOf(chunks);
    }

    /** The {@code POST /v1/ledger/entries} body of one balanced opening entry. */
    public static String fundingEntryBody(List<String> accounts, String liabilityId, long topUpMinor) {
        if (accounts.isEmpty()) {
            throw new IllegalArgumentException("a funding entry needs at least one account");
        }
        StringBuilder postings = new StringBuilder();
        for (String account : accounts) {
            if (!postings.isEmpty()) {
                postings.append(',');
            }
            postings.append("{\"account_id\":\"").append(account)
                    .append("\",\"amount_minor\":").append(topUpMinor)
                    .append(",\"currency\":\"CAD\",\"layer\":\"POSTED\"}");
        }
        long liabilityAmount = Math.multiplyExact(topUpMinor, (long) accounts.size());
        postings.append(",{\"account_id\":\"").append(liabilityId)
                .append("\",\"amount_minor\":").append(-liabilityAmount)
                .append(",\"currency\":\"CAD\",\"layer\":\"POSTED\"}");
        return "{\"type\":\"OPENING\",\"description\":\"load-test account funding\","
                + "\"postings\":[" + postings + "],\"metadata\":{}}";
    }

    private static Response get(HttpClient client, String url, String apiKey) {
        return send(client, HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "application/json")
                .GET()
                .build());
    }

    private static Response post(HttpClient client, String url, String apiKey, String body) {
        return send(client, HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey())
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build());
    }

    /** A fresh K32 key per funding entry: a valid RFC 8941 token with 32 hex characters. */
    private static String idempotencyKey() {
        return "ik_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static Response send(HttpClient client, HttpRequest request) {
        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body());
        } catch (IOException failure) {
            throw new IllegalStateException("load-test funding request failed: " + request.uri(), failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while funding the load-test accounts", interrupted);
        }
    }

    /** The status and body of one funding exchange. */
    public record Response(int status, String body) {
    }
}
