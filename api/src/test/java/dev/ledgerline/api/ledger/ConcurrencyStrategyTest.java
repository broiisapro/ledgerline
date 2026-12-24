package dev.ledgerline.api.ledger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** The setting's names, and the transaction each strategy asks for, without a database. */
class ConcurrencyStrategyTest {

    @AfterEach
    void clearIsolation() {
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(null);
    }

    @ParameterizedTest
    @CsvSource({"optimistic, OPTIMISTIC", "serializable, SERIALIZABLE", "pessimistic, PESSIMISTIC",
            "Pessimistic, PESSIMISTIC"})
    void readsTheSettingInAnyLetterCase(String name, ConcurrencyStrategy expected) {
        assertEquals(expected, ConcurrencyStrategy.parse(name));
    }

    @Test
    void anUnknownNameIsRefusedWithTheNamesThatWork() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> ConcurrencyStrategy.parse("optimsitic"));

        assertTrue(failure.getMessage().contains("'optimsitic'"), failure.getMessage());
        assertTrue(failure.getMessage().contains("optimistic, serializable, pessimistic"), failure.getMessage());
    }

    @ParameterizedTest
    @CsvSource({"OPTIMISTIC, " + TransactionDefinition.ISOLATION_DEFAULT,
            "SERIALIZABLE, " + TransactionDefinition.ISOLATION_SERIALIZABLE,
            "PESSIMISTIC, " + TransactionDefinition.ISOLATION_DEFAULT})
    void onlySerializableRaisesTheIsolationLevel(ConcurrencyStrategy strategy, int isolation) {
        assertEquals(isolation, strategy.transactionTemplate(new NoTransactions()).getIsolationLevel());
    }

    @Test
    void serializableRefusesAWeakerTransaction() {
        assertThrows(IllegalStateException.class, ConcurrencyStrategy.SERIALIZABLE::requireSuitableTransaction);

        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                TransactionDefinition.ISOLATION_REPEATABLE_READ);
        assertThrows(IllegalStateException.class, ConcurrencyStrategy.SERIALIZABLE::requireSuitableTransaction);

        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                TransactionDefinition.ISOLATION_SERIALIZABLE);
        assertDoesNotThrow(ConcurrencyStrategy.SERIALIZABLE::requireSuitableTransaction);
    }

    @ParameterizedTest
    @EnumSource(value = ConcurrencyStrategy.class, names = {"OPTIMISTIC", "PESSIMISTIC"})
    void theOthersAcceptTheDefaultIsolation(ConcurrencyStrategy strategy) {
        assertDoesNotThrow(strategy::requireSuitableTransaction);
    }

    private static final class NoTransactions implements PlatformTransactionManager {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
        }

        @Override
        public void rollback(TransactionStatus status) {
        }
    }
}
