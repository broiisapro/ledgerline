package dev.ledgerline.api.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.FxMath;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/**
 * The FX rate sources (FR-1.9), without a database or a network: the bundled table's arithmetic and
 * date fallback, and the Bank of Canada provider against a stubbed HTTP response — including the
 * one-fetch-per-day cache and the fall back to the synthetic table on any error.
 */
class FxRateProviderTest {

    private static final LocalDate DATE = LocalDate.parse("2026-10-17");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-17T12:00:00Z"), ZoneOffset.UTC);
    private static final String VALET_JSON = """
            {"observations":[{"d":"2026-10-16","FXUSDCAD":{"v":"1.40000000"},"FXEURCAD":{"v":"1.50000000"}}]}
            """;

    private final FixedFxRateProvider fixed = new FixedFxRateProvider();

    @Test
    void theBundledTableDerivesEveryPairThroughCad() {
        assertEquals(new BigDecimal("1.00000000"), fixed.rate(CurrencyCode.CAD, CurrencyCode.CAD, DATE));

        BigDecimal cadToUsd = fixed.rate(CurrencyCode.CAD, CurrencyCode.USD, DATE);
        BigDecimal usdToCad = fixed.rate(CurrencyCode.USD, CurrencyCode.CAD, DATE);
        assertEquals(0, cadToUsd.multiply(usdToCad).setScale(6, RoundingMode.HALF_EVEN)
                .compareTo(BigDecimal.ONE.setScale(6)), "a pair and its inverse multiply to one");

        BigDecimal cadToEur = fixed.rate(CurrencyCode.CAD, CurrencyCode.EUR, DATE);
        BigDecimal cadToJpy = fixed.rate(CurrencyCode.CAD, CurrencyCode.JPY, DATE);
        assertEquals(cadToEur.divide(cadToUsd, FxMath.RATE_SCALE, RoundingMode.HALF_EVEN),
                fixed.rate(CurrencyCode.USD, CurrencyCode.EUR, DATE), "cross rates go through CAD");
        assertEquals(8, cadToJpy.scale());
        assertEquals(8, cadToUsd.scale());
    }

    @Test
    void aDateAfterTheLastRowUsesTheLastObservation() {
        LocalDate beyond = LocalDate.parse("2028-01-01");
        assertEquals(fixed.rate(CurrencyCode.CAD, CurrencyCode.USD, LocalDate.parse("2027-03-31")),
                fixed.rate(CurrencyCode.CAD, CurrencyCode.USD, beyond));
    }

    @Test
    void bocValetParsesTheObservationsAndFetchesAtMostOncePerDay() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(BocValetFxRateProvider.URL))
                .andRespond(withSuccess(VALET_JSON, MediaType.APPLICATION_JSON));
        FxRateProvider provider = new BocValetFxRateProvider(builder.build(), CLOCK, fixed);

        assertEquals(new BigDecimal("0.71428571"), provider.rate(CurrencyCode.CAD, CurrencyCode.USD, DATE));
        assertEquals(new BigDecimal("0.93333334"), provider.rate(CurrencyCode.USD, CurrencyCode.EUR, DATE));
        assertEquals("boc-valet", provider.source());

        server.verify();
    }

    @Test
    void bocValetFallsBackToTheBundledTableOnAnyError() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(BocValetFxRateProvider.URL)).andRespond(withServerError());
        FxRateProvider provider = new BocValetFxRateProvider(builder.build(), CLOCK, fixed);

        assertEquals(fixed.rate(CurrencyCode.CAD, CurrencyCode.USD, DATE),
                provider.rate(CurrencyCode.CAD, CurrencyCode.USD, DATE));

        server.verify();
    }

    @Test
    void bocValetNeverFetchesForJpy() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        FxRateProvider provider = new BocValetFxRateProvider(builder.build(), CLOCK, fixed);

        assertEquals(fixed.rate(CurrencyCode.CAD, CurrencyCode.JPY, DATE),
                provider.rate(CurrencyCode.CAD, CurrencyCode.JPY, DATE));

        server.verify();
    }
}
