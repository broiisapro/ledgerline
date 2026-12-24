package dev.ledgerline.api.web.rails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.iso20022.CreditTransferInitiation;
import dev.ledgerline.api.iso20022.Pain001;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Money;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** The pain.001 export over HTTP: the stored payout comes out, and only for its own merchant. */
@AutoConfigureMockMvc
class PayoutPain001IT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void aPayoutIsExportedAsStoredAndTheSameWayEveryTime() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        jdbc.update("update merchants set name = ? where id = ?", "Café & Söhne", merchant.merchantId().value());
        String payout = insertPayout(merchant);

        byte[] first = export(merchant, payout);

        CreditTransferInitiation instruction = Pain001.read(first);
        assertThat(instruction.messageId()).isEqualTo(payout);
        assertThat(instruction.endToEndId()).isEqualTo(payout);
        assertThat(instruction.createdAt()).isEqualTo(Instant.parse("2026-12-24T06:30:15.123456Z"));
        assertThat(instruction.executionDate()).isEqualTo(LocalDate.of(2026, 12, 24));
        assertThat(instruction.amount()).isEqualTo(Money.of(2_500, CurrencyCode.CAD));
        assertThat(instruction.creditor().name()).isEqualTo("Café & Söhne");
        assertThat(instruction.creditor().account()).isEqualTo(merchant.merchantId().value());
        assertThat(export(merchant, payout)).isEqualTo(first);
    }

    @Test
    void anotherMerchantsPayoutAndAnUnknownOneAreNotFound() throws Exception {
        AuthTestSupport.NewMerchant owner = AuthTestSupport.from(context).newMerchant();
        AuthTestSupport.NewMerchant other = AuthTestSupport.from(context).newMerchant();
        String payout = insertPayout(owner);

        for (String id : new String[] {payout, "po_missing"}) {
            mockMvc.perform(get("/v1/payouts/" + id + "/pain001")
                            .accept(MediaType.APPLICATION_XML)
                            .header(HttpHeaders.AUTHORIZATION, other.authorization()))
                    .andExpect(status().isNotFound())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("not_found"));
        }
        mockMvc.perform(get("/v1/payouts/" + payout + "/pain001")).andExpect(status().isUnauthorized());
    }

    private byte[] export(AuthTestSupport.NewMerchant merchant, String payout) throws Exception {
        return mockMvc.perform(get("/v1/payouts/" + payout + "/pain001")
                        .accept(MediaType.APPLICATION_XML)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_XML))
                .andReturn().getResponse().getContentAsByteArray();
    }

    private String insertPayout(AuthTestSupport.NewMerchant merchant) {
        String id = "po_" + UUID.randomUUID().toString().replace("-", "").substring(0, 26);
        jdbc.update("insert into payouts (id, merchant_id, currency, amount_minor, payout_date, status, created_at) "
                        + "values (?, ?, 'CAD', 2500, date '2026-12-24', 'failed', "
                        + "timestamptz '2026-12-24T06:30:15.123456Z')",
                id, merchant.merchantId().value());
        return id;
    }
}
