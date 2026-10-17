package dev.ledgerline.sim;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * HTTP entry point of the simulated card processor and bank rail (port 8081).
 * The engine itself is a plain library so it can also run embedded in the API.
 */
@SpringBootApplication
public class SimHttpApp {

    public static void main(String[] args) {
        SpringApplication.run(SimHttpApp.class, args);
    }
}
