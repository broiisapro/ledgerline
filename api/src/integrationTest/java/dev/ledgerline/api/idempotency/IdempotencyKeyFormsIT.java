package dev.ledgerline.api.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** A key with and without quotes is one key, for new requests and for those stored before that was so. */
@AutoConfigureMockMvc
class IdempotencyKeyFormsIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private JdbcTemplate jdbc;

    @Value("${spring.flyway.url}")
    private String url;
    @Value("${spring.flyway.user}")
    private String owner;
    @Value("${spring.flyway.password}")
    private String password;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void newMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant();
    }

    @Test
    void aBareUuidThatStartsWithADigitIsReplayedInBothForms() throws Exception {
        String key = "3" + UUID.randomUUID().toString().substring(1);
        String created = create(key)
                .andExpect(status().isCreated())
                .andExpect(ContractValidation.valid())
                .andReturn().getResponse().getContentAsString();

        for (String form : List.of(key, '"' + key + '"')) {
            String replayed = create(form)
                    .andExpect(status().isCreated())
                    .andExpect(header().string("Idempotent-Replayed", "true"))
                    .andReturn().getResponse().getContentAsString();
            assertEquals(created, replayed);
        }
        assertEquals(1, jdbc.queryForObject("select count(*) from payment_intents where merchant_id = ?",
                Integer.class, merchant.merchantId().value()));
    }

    @Test
    void aKeyWithOtherCharactersIsStillRefused() throws Exception {
        create("3 4")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"))
                .andExpect(jsonPath("$.detail").value(
                        "the Idempotency-Key header must be an RFC 8941 sf-string or a bare token"));
    }

    @Test
    void storedKeysLoseTheirQuotesUnlessTheBareKeyIsTaken() throws SQLException {
        String schema = "before_keys_without_quotes";
        migrate(schema, "534?");
        try (Connection connection = DriverManager.getConnection(url, owner, password);
                Statement statement = connection.createStatement()) {
            connection.setSchema(schema);
            statement.execute("insert into merchants (id, name) values ('mch_1', 'a'), ('mch_2', 'b')");
            statement.execute("""
                    insert into idempotency_keys (merchant_id, key, fingerprint, expires_at)
                    values ('mch_1', '"3f-a"', 'f', now()), ('mch_1', '"a*b"', 'f', now()),
                           ('mch_1', '"9*"', 'f', now()), ('mch_1', '"a b"', 'f', now()),
                           ('mch_1', '"a\\"', 'f', now()), ('mch_1', '""', 'f', now()),
                           ('mch_1', 'bare', 'f', now()),
                           ('mch_1', '"both"', 'f', now()), ('mch_1', 'both', 'f', now()),
                           ('mch_2', '"both"', 'f', now())
                    """);

            migrate(schema, "latest");

            assertEquals(List.of("mch_1 \"\"", "mch_1 \"9*\"", "mch_1 \"a b\"", "mch_1 \"a\\\"", "mch_1 \"both\"",
                            "mch_1 3f-a", "mch_1 a*b", "mch_1 bare", "mch_1 both", "mch_2 both"),
                    DSL.using(connection, SQLDialect.POSTGRES)
                            .fetch("select merchant_id || ' ' || key from idempotency_keys")
                            .getValues(0, String.class).stream().sorted().toList());
        }
    }

    private void migrate(String schema, String target) {
        Flyway.configure()
                .dataSource(url, owner, password)
                .schemas(schema)
                .locations("classpath:db/migration")
                .outOfOrder(true)
                .target(target)
                .load()
                .migrate();
    }

    private ResultActions create(String key) throws Exception {
        return mockMvc.perform(post("/v1/payment_intents")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":100,\"currency\":\"CAD\"}"));
    }
}
