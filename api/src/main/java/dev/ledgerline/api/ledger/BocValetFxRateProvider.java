package dev.ledgerline.api.ledger;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.FxMath;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The optional Bank of Canada Valet rate source (FR-1.9): the daily indicative rates for
 * USD/CAD and EUR/CAD, fetched at most once per UTC business day and cached. Any failure — network,
 * HTTP status, unexpected payload — falls back to the bundled synthetic table, so a quote can
 * always be produced; JPY is never fetched and always comes from the fallback.
 *
 * <p>Rates are never committed: the response is parsed in memory, and the provider is only
 * constructed when {@code ledgerline.ledger.fx.provider=boc-valet}.
 */
public class BocValetFxRateProvider implements FxRateProvider {

    static final String URL = "https://www.bankofcanada.ca/valet/observations/FXUSDCAD,FXEURCAD/json?recent=1";

    private static final Logger LOG = LoggerFactory.getLogger(BocValetFxRateProvider.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final RestClient client;
    private final Clock clock;
    private final FxRateProvider fallback;

    private volatile LocalDate cachedDate;
    private volatile Map<CurrencyCode, BigDecimal> cachedPerCad;

    public BocValetFxRateProvider(RestClient client, Clock clock, FxRateProvider fallback) {
        this.client = Objects.requireNonNull(client, "client");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.fallback = Objects.requireNonNull(fallback, "fallback");
    }

    @Override
    public BigDecimal rate(CurrencyCode from, CurrencyCode to, LocalDate businessDate) {
        if (from == CurrencyCode.JPY || to == CurrencyCode.JPY) {
            return fallback.rate(from, to, businessDate);
        }
        Map<CurrencyCode, BigDecimal> perCad = perCad();
        BigDecimal fromPerCad = perCad.get(from);
        BigDecimal toPerCad = perCad.get(to);
        if (fromPerCad == null || toPerCad == null) {
            return fallback.rate(from, to, businessDate);
        }
        return toPerCad.divide(fromPerCad, FxMath.RATE_SCALE, RoundingMode.HALF_EVEN);
    }

    @Override
    public String source() {
        return "boc-valet";
    }

    /** The cached per-CAD rates for today, or a fresh fetch when the cache is from another day. */
    private Map<CurrencyCode, BigDecimal> perCad() {
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        if (today.equals(cachedDate) && cachedPerCad != null) {
            return cachedPerCad;
        }
        synchronized (this) {
            if (today.equals(cachedDate) && cachedPerCad != null) {
                return cachedPerCad;
            }
            Map<CurrencyCode, BigDecimal> fetched = fetch();
            cachedPerCad = fetched;
            cachedDate = today;
            return fetched;
        }
    }

    /**
     * One Valet call: {@code FXUSDCAD} and {@code FXEURCAD} are CAD per one unit of the foreign
     * currency, so the per-CAD rate is their reciprocal. CAD is the pivot at 1.
     */
    private Map<CurrencyCode, BigDecimal> fetch() {
        Map<CurrencyCode, BigDecimal> perCad = new EnumMap<>(CurrencyCode.class);
        perCad.put(CurrencyCode.CAD, BigDecimal.ONE.setScale(FxMath.RATE_SCALE));
        try {
            String body = client.get().uri(URL).retrieve().body(String.class);
            JsonNode observation = JSON.readTree(body).path("observations").path(0);
            perCad.put(CurrencyCode.USD, reciprocal(observation.path("FXUSDCAD").path("v").asString()));
            perCad.put(CurrencyCode.EUR, reciprocal(observation.path("FXEURCAD").path("v").asString()));
            return perCad;
        } catch (RuntimeException failure) {
            LOG.warn("Bank of Canada Valet rates unavailable; using the bundled synthetic table", failure);
            return syntheticFallback();
        }
    }

    private Map<CurrencyCode, BigDecimal> syntheticFallback() {
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        Map<CurrencyCode, BigDecimal> perCad = new EnumMap<>(CurrencyCode.class);
        for (CurrencyCode currency : CurrencyCode.values()) {
            perCad.put(currency, currency == CurrencyCode.CAD
                    ? BigDecimal.ONE.setScale(FxMath.RATE_SCALE)
                    : new BigDecimal("1").divide(fallback.rate(currency, CurrencyCode.CAD, today),
                            FxMath.RATE_SCALE, RoundingMode.HALF_EVEN));
        }
        return perCad;
    }

    private static BigDecimal reciprocal(String cadPerUnit) {
        if (cadPerUnit == null || cadPerUnit.isBlank()) {
            throw new IllegalStateException("the Valet response does not carry the requested observation");
        }
        return BigDecimal.ONE.divide(new BigDecimal(cadPerUnit), FxMath.RATE_SCALE, RoundingMode.HALF_EVEN);
    }
}
