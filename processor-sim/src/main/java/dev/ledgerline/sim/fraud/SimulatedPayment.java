package dev.ledgerline.sim.fraud;

import dev.ledgerline.core.CurrencyCode;
import java.time.Duration;

/**
 * One payment a customer makes at a simulated merchant.
 *
 * @param after    the time since the payment before it; zero within a burst
 * @param refunded whether the customer asks for the money back afterwards
 */
public record SimulatedPayment(FraudLabel label, Duration after, long amountMinor, CurrencyCode currency,
                               String paymentMethod, String cardCountry, String ipCountry, boolean refunded) {
}
