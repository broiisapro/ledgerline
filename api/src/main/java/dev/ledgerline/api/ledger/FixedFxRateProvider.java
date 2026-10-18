package dev.ledgerline.api.ledger;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.FxMath;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;
import org.springframework.core.io.ClassPathResource;

/**
 * The bundled synthetic FX table (FR-1.9): mid rates expressed as units of each currency per 1 CAD,
 * produced by a small seeded daily random walk and clearly labelled synthetic in the file's header.
 *
 * <p>The rate for a business date is the row with the greatest date not after it, so a weekend or a
 * future date uses the most recent observation. Every pair is derived through CAD, which is the
 * table's pivot: {@code rate(from, to) = perCad[to] / perCad[from]}, rounded HALF_EVEN at the
 * contract's 8 decimal places.
 */
public class FixedFxRateProvider implements FxRateProvider {

    static final String RESOURCE = "fx/synthetic-rates.csv";

    private final NavigableMap<LocalDate, Map<CurrencyCode, BigDecimal>> ratesByDate = new TreeMap<>();

    public FixedFxRateProvider() {
        this(new ClassPathResource(RESOURCE));
    }

    FixedFxRateProvider(org.springframework.core.io.Resource resource) {
        try (InputStream input = resource.getInputStream();
                BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#") || line.startsWith("date,")) {
                    continue;
                }
                String[] columns = line.split(",");
                if (columns.length != CurrencyCode.values().length + 1) {
                    throw new IllegalStateException("synthetic rate row must have a date and one rate per currency: "
                            + line);
                }
                Map<CurrencyCode, BigDecimal> rates = new LinkedHashMap<>();
                for (int i = 0; i < CurrencyCode.values().length; i++) {
                    rates.put(CurrencyCode.values()[i], new BigDecimal(columns[i + 1]).setScale(FxMath.RATE_SCALE));
                }
                ratesByDate.put(LocalDate.parse(columns[0]), rates);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("cannot read the bundled synthetic FX table", failure);
        }
        if (ratesByDate.isEmpty()) {
            throw new IllegalStateException("the bundled synthetic FX table is empty");
        }
    }

    @Override
    public BigDecimal rate(CurrencyCode from, CurrencyCode to, LocalDate businessDate) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(businessDate, "businessDate");
        Map.Entry<LocalDate, Map<CurrencyCode, BigDecimal>> row = ratesByDate.floorEntry(businessDate);
        if (row == null) {
            row = ratesByDate.firstEntry();
        }
        BigDecimal fromPerCad = row.getValue().get(from);
        BigDecimal toPerCad = row.getValue().get(to);
        return toPerCad.divide(fromPerCad, FxMath.RATE_SCALE, RoundingMode.HALF_EVEN);
    }

    @Override
    public String source() {
        return "fixed";
    }
}
