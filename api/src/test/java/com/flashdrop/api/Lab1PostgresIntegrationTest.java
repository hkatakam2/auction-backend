package com.flashdrop.api;

import com.flashdrop.api.config.RequestIdFilter;
import com.flashdrop.api.repository.InventoryItem;
import com.flashdrop.api.repository.InventoryRepository;
import com.flashdrop.api.security.AuthRbacFilter;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.JwtService;
import com.flashdrop.api.security.Role;
import com.flashdrop.api.security.TenantTransactionTemplate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ExtendWith(Lab1PostgresIntegrationTest.PostgresAvailableCondition.class)
class Lab1PostgresIntegrationTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-06-01T12:00:00Z");

    @TestConfiguration
    static class FixedClockTestConfig {
        @Bean
        @Primary
        Clock testClock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        }
    }

    static class PostgresAvailableCondition implements ExecutionCondition {
        @Override
        public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("localhost", 5432), 500);
                return ConditionEvaluationResult.enabled("PostgreSQL is reachable on localhost:5432");
            } catch (Exception ex) {
                return ConditionEvaluationResult.disabled("Skipping Postgres integration test (localhost:5432 unreachable)");
            }
        }
    }

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private RequestIdFilter requestIdFilter;

    @Autowired
    private AuthRbacFilter authRbacFilter;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private InventoryRepository inventoryRepository;

    @Autowired
    private TenantTransactionTemplate tenantTransactionTemplate;

    private static final AuthenticatedPrincipal ADMIN_PRINCIPAL =
            new AuthenticatedPrincipal(UUID.randomUUID(), Role.ADMIN);

    private MockMvc mockMvc;
    private String adminToken;
    private final List<UUID> createdLotIds = new ArrayList<>();
    private final List<UUID> createdSkuIds = new ArrayList<>();
    private final List<UUID> createdDealerIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        adminToken = jwtService.mintAccessToken(UUID.randomUUID(), Role.ADMIN);
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .addFilters(requestIdFilter, authRbacFilter)
                .build();
    }

    @AfterEach
    void tearDown() {
        for (UUID lotId : createdLotIds) {
            jdbcClient.sql("DELETE FROM lots WHERE id = :id").param("id", lotId).update();
        }
        for (UUID skuId : createdSkuIds) {
            jdbcClient.sql("DELETE FROM inventory_items WHERE sku_id = :skuId").param("skuId", skuId).update();
        }
        tenantTransactionTemplate.executeWithPrincipal(ADMIN_PRINCIPAL, false, () -> {
            for (UUID dealerId : createdDealerIds) {
                jdbcClient.sql("DELETE FROM dealers WHERE id = :id").param("id", dealerId).update();
            }
            return null;
        });
        createdLotIds.clear();
        createdSkuIds.clear();
        createdDealerIds.clear();
    }

    @Test
    void dealersInventoryLotsRoundTripAndUniqueConflictAgainstPostgres() throws Exception {
        String uniqueSuffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "dealer-" + uniqueSuffix + "@example.com";

        MvcResult dealerResult = mockMvc.perform(post("/dealers")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Integration Dealer",
                                  "email": "%s"
                                }
                                """.formatted(email)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.created_at").value(FIXED_NOW.toString()))
                .andExpect(jsonPath("$.updated_at").value(FIXED_NOW.toString()))
                .andReturn();

        String dealerLocation = dealerResult.getResponse().getHeader("Location");
        UUID dealerId = UUID.fromString(dealerLocation.substring("/dealers/".length()));
        createdDealerIds.add(dealerId);

        mockMvc.perform(get(dealerLocation).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(dealerId.toString()))
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.created_at").value(FIXED_NOW.toString()));

        // Duplicate email -> real Postgres SQLState 23505 -> 409 Conflict ProblemDetail
        mockMvc.perform(post("/dealers")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Duplicate Dealer",
                                  "email": "%s"
                                }
                                """.formatted(email)))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("CONFLICT"))
                .andExpect(jsonPath("$.details.sql_state").value("23505"))
                .andExpect(jsonPath("$.request_id").isNotEmpty());

        String skuCode = "SKU-" + uniqueSuffix;
        MvcResult invResult = mockMvc.perform(post("/inventory")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sku_code": "%s",
                                  "name": "Integration SKU",
                                  "unit_price_cents": 25000,
                                  "total_qty": 10,
                                  "available_qty": 8
                                }
                                """.formatted(skuCode)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sku_code").value(skuCode))
                .andExpect(jsonPath("$.created_at").value(FIXED_NOW.toString()))
                .andReturn();

        String invLocation = invResult.getResponse().getHeader("Location");
        UUID skuId = UUID.fromString(invLocation.substring("/inventory/".length()));
        createdSkuIds.add(skuId);

        mockMvc.perform(get(invLocation).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sku_id").value(skuId.toString()))
                .andExpect(jsonPath("$.available_qty").value(8));

        // Duplicate sku_code -> 409 Conflict
        mockMvc.perform(post("/inventory")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sku_code": "%s",
                                  "name": "Dup SKU",
                                  "unit_price_cents": 25000,
                                  "available_qty": 1
                                }
                                """.formatted(skuCode)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        String closeTime = FIXED_NOW.plusSeconds(7200).toString();
        MvcResult lotLinkedResult = mockMvc.perform(post("/lots")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sku_id": "%s",
                                  "title": "Linked Lot",
                                  "description": "Linked to SKU",
                                  "starting_amount_cents": 50000,
                                  "close_time": "%s"
                                }
                                """.formatted(skuId, closeTime)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sku_id").value(skuId.toString()))
                .andExpect(jsonPath("$.starting_amount_cents").value(50000))
                .andExpect(jsonPath("$.currency_code").value("USD"))
                .andExpect(jsonPath("$.close_time").value(closeTime))
                .andExpect(jsonPath("$.created_at").value(FIXED_NOW.toString()))
                .andReturn();

        UUID linkedLotId = UUID.fromString(lotLinkedResult.getResponse().getHeader("Location").substring("/lots/".length()));
        createdLotIds.add(linkedLotId);

        mockMvc.perform(get("/lots/" + linkedLotId).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Linked Lot"))
                .andExpect(jsonPath("$.close_time").value(closeTime));

        // Unlinked lot (null sku_id)
        MvcResult lotUnlinkedResult = mockMvc.perform(post("/lots")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "Unlinked Lot",
                                  "starting_amount_cents": 15000,
                                  "close_time": "%s"
                                }
                                """.formatted(closeTime)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sku_id").isEmpty())
                .andReturn();
        createdLotIds.add(UUID.fromString(lotUnlinkedResult.getResponse().getHeader("Location").substring("/lots/".length())));

        // close_time <= injected clock.instant() rejected
        mockMvc.perform(post("/lots")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "Expired Lot",
                                  "starting_amount_cents": 15000,
                                  "close_time": "%s"
                                }
                                """.formatted(FIXED_NOW.toString())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CLOSE_TIME"))
                .andExpect(jsonPath("$.details[0].field").value("close_time"));

        // Non-existent resource -> 404 Not Found
        mockMvc.perform(get("/lots/" + UUID.randomUUID()).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void databaseCheckConstraintProducesSqlState23514() {
        InventoryItem invalid = new InventoryItem(
                UUID.randomUUID(),
                "SKU-BAD-CHK-" + UUID.randomUUID().toString().substring(0, 8),
                "Invalid Check Item",
                1000L,
                10,
                -5,
                "ACTIVE",
                0L,
                FIXED_NOW,
                FIXED_NOW
        );

        assertThatThrownBy(() -> inventoryRepository.insert(invalid))
                .isInstanceOf(DataAccessException.class)
                .satisfies(ex -> {
                    Throwable cur = ex;
                    SQLException sqlEx = null;
                    while (cur != null) {
                        if (cur instanceof SQLException s) {
                            sqlEx = s;
                            break;
                        }
                        cur = cur.getCause();
                    }
                    assertThat((Throwable) sqlEx).isNotNull();
                    assertThat(sqlEx.getSQLState()).isEqualTo("23514");
                });
    }
}
