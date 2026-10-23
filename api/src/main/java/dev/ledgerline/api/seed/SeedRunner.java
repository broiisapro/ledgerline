package dev.ledgerline.api.seed;

import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * The two one-shot seed modes. {@code full} is the compose demo: it seeds the demo merchant once
 * and exits 0 on a database that already has it, which is what makes {@code docker compose up}
 * repeatable. {@code provision} creates one throwaway merchant and prints its API key, so the smoke
 * check can run against its own merchant instead of the seeded one.
 */
final class SeedRunner {

    private static final Logger LOG = LoggerFactory.getLogger(SeedRunner.class);

    private final SeedProperties properties;
    private final DemoSeed demo;
    private final ObjectMapper mapper;

    SeedRunner(SeedProperties properties, DemoSeed demo, ObjectMapper mapper) {
        this.properties = properties;
        this.demo = demo;
        this.mapper = mapper;
    }

    int run() {
        try {
            return switch (properties.mode()) {
                case "full" -> {
                    demo.clearDoneMarker();
                    if (demo.alreadySeeded()) {
                        LOG.info("demo merchant {} already exists; the seed is a no-op",
                                properties.email());
                        System.out.println("SEED SKIP: demo merchant already seeded");
                        demo.markDone();
                        yield 0;
                    }
                    demo.seed();
                    yield 0;
                }
                case "provision" -> {
                    DemoSeed.Provisioned provisioned = demo.provision();
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("merchant_id", provisioned.merchantId());
                    result.put("email", provisioned.email());
                    result.put("api_key", provisioned.authorization().substring("Bearer ".length()));
                    result.put("authorization", provisioned.authorization());
                    System.out.println("SEED RESULT: " + mapper.writeValueAsString(result));
                    yield 0;
                }
                default -> {
                    System.err.println("SEED ERROR: unknown ledgerline.seed.mode " + properties.mode()
                            + " (use full or provision)");
                    yield 2;
                }
            };
        } catch (SeedException failure) {
            LOG.error("demo seed failed: {}", failure.getMessage());
            System.err.println("SEED ERROR: " + failure.getMessage());
            return 1;
        } catch (RuntimeException failure) {
            LOG.error("demo seed failed", failure);
            System.err.println("SEED ERROR: " + failure);
            return 1;
        }
    }
}
