package dev.ledgerline.api.ledger;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Turns on scheduled work for the ledger: the expired-hold release of FR-1.5. Kept in the ledger's
 * own package so the flag has one obvious owner.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class LedgerSchedulingConfig {
}
