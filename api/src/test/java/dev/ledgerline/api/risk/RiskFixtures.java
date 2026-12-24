package dev.ledgerline.api.risk;

import dev.ledgerline.core.CurrencyCode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.core.io.ClassPathResource;

/** A payment no rule minds, which each test then spoils in one way. */
final class RiskFixtures {

    static final Instant NOW = Instant.parse("2026-12-24T12:00:00Z");

    private RiskFixtures() {
    }

    /** The rules this build ships. */
    static RiskRules shippedRules() {
        return RiskRulesLoader.read(new ClassPathResource("risk/rules.yaml")).rules();
    }

    static RiskFeatures ordinary() {
        return new RiskFeatures(NOW, 5_000, CurrencyCode.CAD, "CA", "CA", NOW.minus(Duration.ofDays(365)),
                List.of(), history(100, "5000", "1000"), new RiskFeatures.RefundHistory(100, 2));
    }

    static RiskFeatures.AmountHistory history(int samples, String mean, String standardDeviation) {
        return new RiskFeatures.AmountHistory(samples, new BigDecimal(mean), new BigDecimal(standardDeviation));
    }

    static RiskFeatures withAttempts(List<Instant> attempts) {
        RiskFeatures f = ordinary();
        return new RiskFeatures(f.now(), f.amountMinor(), f.currency(), f.cardCountry(), f.ipCountry(),
                f.merchantCreatedAt(), attempts, f.amountHistory(), f.refundHistory());
    }

    static RiskFeatures withCountries(String card, String ip) {
        RiskFeatures f = ordinary();
        return new RiskFeatures(f.now(), f.amountMinor(), f.currency(), card, ip, f.merchantCreatedAt(),
                f.priorCardAttempts(), f.amountHistory(), f.refundHistory());
    }

    static RiskFeatures withAmount(long amountMinor, RiskFeatures.AmountHistory history) {
        RiskFeatures f = ordinary();
        return new RiskFeatures(f.now(), amountMinor, f.currency(), f.cardCountry(), f.ipCountry(),
                f.merchantCreatedAt(), f.priorCardAttempts(), history, f.refundHistory());
    }

    static RiskFeatures withRefunds(int succeeded, int refunded) {
        RiskFeatures f = ordinary();
        return new RiskFeatures(f.now(), f.amountMinor(), f.currency(), f.cardCountry(), f.ipCountry(),
                f.merchantCreatedAt(), f.priorCardAttempts(), f.amountHistory(),
                new RiskFeatures.RefundHistory(succeeded, refunded));
    }

    /** A merchant of the given age without any history. */
    static RiskFeatures newMerchant(Duration age, long amountMinor, CurrencyCode currency) {
        return new RiskFeatures(NOW, amountMinor, currency, "CA", "CA", NOW.minus(age), List.of(),
                RiskFeatures.AmountHistory.NONE, RiskFeatures.RefundHistory.NONE);
    }
}
