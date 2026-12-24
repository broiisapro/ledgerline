package dev.ledgerline.api.payments.risk;

/**
 * Decides whether a payment may be charged. Asked once per confirmation, before anything is written
 * and before the processor is called, and always outside a transaction, so an implementation can
 * store its decision in one of its own.
 */
public interface RiskGate {

    RiskVerdict assess(PaymentContext context);
}
