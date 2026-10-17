package dev.ledgerline.api;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Ledgerline API entry point. The application is a simulation only: it accepts
 * documented test cards and never touches real card data or real money.
 */
@SpringBootApplication
public class LedgerlineApplication {

    public static void main(String[] args) {
        SpringApplication.run(LedgerlineApplication.class, args);
    }
}
