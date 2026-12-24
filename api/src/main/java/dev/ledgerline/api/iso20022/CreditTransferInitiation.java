package dev.ledgerline.api.iso20022;

import dev.ledgerline.core.Money;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

/**
 * An instruction to a bank to pay one creditor: the part of {@code pain.001} Ledgerline uses.
 *
 * @param messageId identifies the message and its single payment block
 * @param endToEndId travels with the payment to the creditor
 * @param debtorAgent the debtor's bank
 */
public record CreditTransferInitiation(String messageId, Instant createdAt, LocalDate executionDate,
                                       Party debtor, String debtorAgent, Party creditor, String endToEndId,
                                       Money amount) {

    static final int MAX_ID = 35;
    static final int MAX_ACCOUNT = 34;
    static final int MAX_NAME = 140;

    /** Someone who pays or is paid, with the account the simulated bank knows them by. */
    public record Party(String name, String account) {

        public Party {
            requireText(name, MAX_NAME, "a party's name");
            requireText(account, MAX_ACCOUNT, "an account");
        }
    }

    public CreditTransferInitiation {
        requireText(messageId, MAX_ID, "messageId");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(executionDate, "executionDate");
        Objects.requireNonNull(debtor, "debtor");
        requireText(debtorAgent, MAX_ID, "debtorAgent");
        Objects.requireNonNull(creditor, "creditor");
        requireText(endToEndId, MAX_ID, "endToEndId");
        Objects.requireNonNull(amount, "amount");
    }

    private static void requireText(String value, int maxLength, String what) {
        if (value == null || value.isBlank() || value.codePointCount(0, value.length()) > maxLength) {
            throw new Iso20022Exception(what + " must have 1 to " + maxLength + " characters: " + value);
        }
    }
}
