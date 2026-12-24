package dev.ledgerline.api.iso20022;

import dev.ledgerline.api.iso20022.CreditTransferInitiation.Party;
import dev.ledgerline.core.Money;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Optional;

/**
 * One payment sent from the payer's bank to the payee's: the part of {@code pacs.008} Ledgerline uses.
 *
 * @param messageId identifies the message
 * @param endToEndId travels with the payment to the creditor
 * @param transactionId the rail's reference for the payment
 * @param debtorAgent the debtor's bank
 * @param creditorAgent the creditor's bank
 * @param remittance what the payment is for
 */
public record InterbankTransfer(String messageId, Instant createdAt, LocalDate settlementDate, String endToEndId,
                                String transactionId, Money amount, Payer debtor, String debtorAgent,
                                Party creditor, String creditorAgent, Optional<String> remittance) {

    static final int MAX_ALIAS = 2_048;
    static final int MAX_REMITTANCE = 140;

    /** Someone known by an alias, such as an email address, instead of an account number. */
    public record Payer(String name, String alias) {

        public Payer {
            CreditTransferInitiation.requireText(name, CreditTransferInitiation.MAX_NAME, "the payer's name");
            CreditTransferInitiation.requireText(alias, MAX_ALIAS, "the payer's alias");
        }
    }

    public InterbankTransfer {
        CreditTransferInitiation.requireText(messageId, CreditTransferInitiation.MAX_ID, "messageId");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(settlementDate, "settlementDate");
        CreditTransferInitiation.requireText(endToEndId, CreditTransferInitiation.MAX_ID, "endToEndId");
        CreditTransferInitiation.requireText(transactionId, CreditTransferInitiation.MAX_ID, "transactionId");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(debtor, "debtor");
        CreditTransferInitiation.requireText(debtorAgent, CreditTransferInitiation.MAX_ID, "debtorAgent");
        Objects.requireNonNull(creditor, "creditor");
        CreditTransferInitiation.requireText(creditorAgent, CreditTransferInitiation.MAX_ID, "creditorAgent");
        remittance.ifPresent(text -> CreditTransferInitiation.requireText(text, MAX_REMITTANCE, "remittance"));
    }
}
