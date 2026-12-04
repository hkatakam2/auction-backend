package com.flashdrop.api;

import com.flashdrop.api.config.FutureClockValidator;
import com.flashdrop.api.config.JacksonConfig;
import com.flashdrop.api.config.RequestIdFilter;
import com.flashdrop.api.controller.DealerController;
import com.flashdrop.api.controller.InventoryController;
import com.flashdrop.api.controller.LotController;
import com.flashdrop.api.error.GlobalExceptionHandler;
import com.flashdrop.api.error.ProblemDetailFactory;
import com.flashdrop.api.repository.Dealer;
import com.flashdrop.api.repository.DealerRepository;
import com.flashdrop.api.repository.InventoryItem;
import com.flashdrop.api.repository.InventoryRepository;
import com.flashdrop.api.repository.Lot;
import com.flashdrop.api.repository.LotRepository;
import com.flashdrop.api.security.AuthRbacFilter;
import com.flashdrop.api.security.JwtService;
import com.flashdrop.api.security.PasswordHasher;
import com.flashdrop.api.security.Role;
import com.flashdrop.api.service.DealerService;
import com.flashdrop.api.service.InventoryService;
import com.flashdrop.api.service.LotService;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import tools.jackson.databind.json.JsonMapper;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class Lab1HttpContractTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-06-01T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
    private static final String TEST_JWT_SECRET = "test-jwt-secret-at-least-32-bytes-long-for-hs256";

    private MockMvc mockMvc;
    private String adminToken;
    private DealerRepository dealerRepository;
    private InventoryRepository inventoryRepository;
    private LotRepository lotRepository;
    private Map<UUID, Dealer> dealerStore;
    private Map<UUID, InventoryItem> inventoryStore;
    private Map<UUID, Lot> lotStore;

    @BeforeEach
    void setUp() {
        dealerStore = new ConcurrentHashMap<>();
        inventoryStore = new ConcurrentHashMap<>();
        lotStore = new ConcurrentHashMap<>();

        dealerRepository = mock(DealerRepository.class);
        doAnswer(inv -> {
            Dealer d = inv.getArgument(0);
            dealerStore.put(d.id(), d);
            return null;
        }).when(dealerRepository).insert(any(Dealer.class));
        when(dealerRepository.findById(any(UUID.class)))
                .thenAnswer(inv -> Optional.ofNullable(dealerStore.get(inv.getArgument(0))));

        inventoryRepository = mock(InventoryRepository.class);
        doAnswer(inv -> {
            InventoryItem item = inv.getArgument(0);
            inventoryStore.put(item.skuId(), item);
            return null;
        }).when(inventoryRepository).insert(any(InventoryItem.class));
        when(inventoryRepository.findBySkuId(any(UUID.class)))
                .thenAnswer(inv -> Optional.ofNullable(inventoryStore.get(inv.getArgument(0))));

        lotRepository = mock(LotRepository.class);
        doAnswer(inv -> {
            Lot lot = inv.getArgument(0);
            lotStore.put(lot.id(), lot);
            return null;
        }).when(lotRepository).insert(any(Lot.class));
        when(lotRepository.findById(any(UUID.class)))
                .thenAnswer(inv -> Optional.ofNullable(lotStore.get(inv.getArgument(0))));

        PasswordHasher passwordHasher = new PasswordHasher();
        DealerService dealerService = new DealerService(dealerRepository, passwordHasher, FIXED_CLOCK);
        InventoryService inventoryService = new InventoryService(inventoryRepository, FIXED_CLOCK);
        LotService lotService = new LotService(lotRepository, FIXED_CLOCK);

        JsonMapper.Builder mapperBuilder = JsonMapper.builder();
        new JacksonConfig().strictJsonMapperCustomizer().customize(mapperBuilder);
        JsonMapper jsonMapper = mapperBuilder.build();
        JacksonJsonHttpMessageConverter jsonConverter = new JacksonJsonHttpMessageConverter(jsonMapper);

        ProblemDetailFactory problemDetailFactory = new ProblemDetailFactory();
        JwtService jwtService = new JwtService(TEST_JWT_SECRET, FIXED_CLOCK);
        adminToken = jwtService.mintAccessToken(UUID.randomUUID(), Role.ADMIN);
        AuthRbacFilter authRbacFilter = new AuthRbacFilter(jwtService, problemDetailFactory, jsonMapper);

        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.setConstraintValidatorFactory(new ConstraintValidatorFactory() {
            @Override
            public <T extends ConstraintValidator<?, ?>> T getInstance(Class<T> key) {
                if (key == FutureClockValidator.class) {
                    return key.cast(new FutureClockValidator(FIXED_CLOCK));
                }
                try {
                    return key.getDeclaredConstructor().newInstance();
                } catch (Exception e) {
                    throw new IllegalStateException("Cannot instantiate validator " + key, e);
                }
            }

            @Override
            public void releaseInstance(ConstraintValidator<?, ?> instance) {
            }
        });
        validator.afterPropertiesSet();

        mockMvc = MockMvcBuilders.standaloneSetup(
                        new DealerController(dealerService),
                        new InventoryController(inventoryService),
                        new LotController(lotService)
                )
                .setControllerAdvice(new GlobalExceptionHandler(problemDetailFactory))
                .setMessageConverters(jsonConverter)
                .setValidator(validator)
                .addFilters(new RequestIdFilter(), authRbacFilter)
                .build();
    }

    @Test
    void dealersCreateAndGetUseInjectedClockAndSnakeCase() throws Exception {
        MvcResult createResult = mockMvc.perform(post("/dealers")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Apex Motors",
                                  "email": "apex@example.com"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().exists(RequestIdFilter.REQUEST_ID_HEADER))
                .andExpect(jsonPath("$.name").value("Apex Motors"))
                .andExpect(jsonPath("$.email").value("apex@example.com"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.created_at").value(FIXED_NOW.toString()))
                .andExpect(jsonPath("$.updated_at").value(FIXED_NOW.toString()))
                .andReturn();

        String location = createResult.getResponse().getHeader("Location");
        assertThat(location).startsWith("/dealers/");

        mockMvc.perform(get(location).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("apex@example.com"))
                .andExpect(jsonPath("$.created_at").value(FIXED_NOW.toString()));
    }

    @Test
    void inventoryCreateAndGetHappyPath() throws Exception {
        MvcResult createResult = mockMvc.perform(post("/inventory")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sku_code": "SKU-100",
                                  "name": "GT3 RS Carbon Wing",
                                  "unit_price_cents": 450000,
                                  "available_qty": 12
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sku_code").value("SKU-100"))
                .andExpect(jsonPath("$.unit_price_cents").value(450000))
                .andExpect(jsonPath("$.total_qty").value(12))
                .andExpect(jsonPath("$.available_qty").value(12))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.created_at").value(FIXED_NOW.toString()))
                .andReturn();

        String location = createResult.getResponse().getHeader("Location");
        assertThat(location).startsWith("/inventory/");

        mockMvc.perform(get(location).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sku_code").value("SKU-100"));
    }

    @Test
    void lotsCreateAndGetHappyPath() throws Exception {
        String futureClose = FIXED_NOW.plusSeconds(3600).toString();
        MvcResult createResult = mockMvc.perform(post("/lots")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "Lot 01 - Rare Watch",
                                  "starting_amount_cents": 100000,
                                  "close_time": "%s"
                                }
                                """.formatted(futureClose)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.title").value("Lot 01 - Rare Watch"))
                .andExpect(jsonPath("$.starting_amount_cents").value(100000))
                .andExpect(jsonPath("$.currency_code").value("USD"))
                .andExpect(jsonPath("$.min_increment_cents").value(100))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.close_time").value(futureClose))
                .andExpect(jsonPath("$.created_at").value(FIXED_NOW.toString()))
                .andReturn();

        String location = createResult.getResponse().getHeader("Location");
        assertThat(location).startsWith("/lots/");

        mockMvc.perform(get(location).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Lot 01 - Rare Watch"));
    }

    @Test
    void rejectsUnknownJsonFieldWith400ProblemDetail() throws Exception {
        MvcResult result = mockMvc.perform(post("/dealers")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Apex Motors",
                                  "email": "apex@example.com",
                                  "unexpected_field": "boom"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"))
                .andExpect(jsonPath("$.message").exists())
                .andExpect(jsonPath("$.details.unknown_field").value("unexpected_field"))
                .andExpect(jsonPath("$.request_id").isNotEmpty())
                .andReturn();

        String headerReqId = result.getResponse().getHeader(RequestIdFilter.REQUEST_ID_HEADER);
        assertThat(result.getResponse().getContentAsString()).contains(headerReqId);
    }

    @Test
    void rejectsNegativeAvailableQtyAndExceedingTotalQty() throws Exception {
        mockMvc.perform(post("/inventory")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sku_code": "SKU-NEG",
                                  "name": "Negative Qty Item",
                                  "unit_price_cents": 1000,
                                  "available_qty": -1
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[0].field").value("available_qty"))
                .andExpect(jsonPath("$.request_id").isNotEmpty());

        mockMvc.perform(post("/inventory")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sku_code": "SKU-OVER",
                                  "name": "Over Qty Item",
                                  "unit_price_cents": 1000,
                                  "total_qty": 5,
                                  "available_qty": 6
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[0].field").value("available_qty"));
    }

    @Test
    void rejectsNonPositiveStartingAmountCents() throws Exception {
        String futureClose = FIXED_NOW.plusSeconds(3600).toString();
        for (long badPrice : new long[]{0L, -500L}) {
            mockMvc.perform(post("/lots")
                            .header("Authorization", "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "title": "Invalid Price Lot",
                                      "starting_amount_cents": %d,
                                      "close_time": "%s"
                                    }
                                    """.formatted(badPrice, futureClose)))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details[0].field").value("starting_amount_cents"))
                    .andExpect(jsonPath("$.request_id").isNotEmpty());
        }
    }

    @Test
    void rejectsCloseTimeAtOrBeforeInjectedClockNow() throws Exception {
        for (Instant badCloseTime : new Instant[]{FIXED_NOW, FIXED_NOW.minusSeconds(1)}) {
            mockMvc.perform(post("/lots")
                            .header("Authorization", "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "title": "Past Or Equal Close Time Lot",
                                      "starting_amount_cents": 1000,
                                      "close_time": "%s"
                                    }
                                    """.formatted(badCloseTime.toString())))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("INVALID_CLOSE_TIME"))
                    .andExpect(jsonPath("$.details[0].field").value("close_time"))
                    .andExpect(jsonPath("$.request_id").isNotEmpty());
        }
    }

    @Test
    void mapsMissingRowsTo404AndSqlStates23505And23514() throws Exception {
        UUID missingId = UUID.randomUUID();
        mockMvc.perform(get("/dealers/" + missingId).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.details.resource").value("dealer"))
                .andExpect(jsonPath("$.request_id").isNotEmpty());

        when(dealerRepository.findById(missingId)).thenThrow(new EmptyResultDataAccessException(1));
        mockMvc.perform(get("/dealers/" + missingId).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        doThrow(new DataIntegrityViolationException("dup", new SQLException("unique", "23505")))
                .when(dealerRepository).insert(any(Dealer.class));
        mockMvc.perform(post("/dealers")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Duplicate Dealer",
                                  "email": "dup@example.com"
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("CONFLICT"))
                .andExpect(jsonPath("$.details.sql_state").value("23505"))
                .andExpect(jsonPath("$.request_id").isNotEmpty());

        doThrow(new DataIntegrityViolationException("chk", new SQLException("check", "23514")))
                .when(inventoryRepository).insert(any(InventoryItem.class));
        mockMvc.perform(post("/inventory")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sku_code": "SKU-CHK",
                                  "name": "Check Violation",
                                  "unit_price_cents": 1000,
                                  "available_qty": 1
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("CHECK_VIOLATION"))
                .andExpect(jsonPath("$.details.sql_state").value("23514"))
                .andExpect(jsonPath("$.request_id").isNotEmpty());
    }

    @Test
    void mapsInvalidUuidTo400AndUnexpectedErrorTo500WithoutStackTraceLeakAndDistinctRequestIds() throws Exception {
        MvcResult first = mockMvc.perform(get("/lots/not-a-uuid").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
                .andExpect(jsonPath("$.request_id").isNotEmpty())
                .andReturn();

        doThrow(new RuntimeException("secret db password leaked in stacktrace"))
                .when(lotRepository).findById(any(UUID.class));

        MvcResult second = mockMvc.perform(get("/lots/" + UUID.randomUUID()).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("An unexpected internal error occurred"))
                .andExpect(jsonPath("$.details").isMap())
                .andExpect(jsonPath("$.request_id").isNotEmpty())
                .andReturn();

        String secondBody = second.getResponse().getContentAsString();
        assertThat(secondBody)
                .doesNotContain("secret")
                .doesNotContain("RuntimeException")
                .doesNotContain("java.lang");

        String reqId1 = first.getResponse().getHeader(RequestIdFilter.REQUEST_ID_HEADER);
        String reqId2 = second.getResponse().getHeader(RequestIdFilter.REQUEST_ID_HEADER);
        assertThat(reqId1).isNotBlank().isNotEqualTo(reqId2);
    }
}
