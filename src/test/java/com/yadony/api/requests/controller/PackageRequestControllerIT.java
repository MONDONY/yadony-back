package com.yadony.api.requests.controller;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.requests.dto.*;
import com.yadony.api.requests.entity.*;
import com.yadony.api.requests.service.PackageRequestService;
import com.yadony.api.requests.service.PriceEstimationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.http.HttpStatus.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class PackageRequestControllerIT {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    /** Vraie règle de valeur du colis du contexte (le service, lui, est bouchonné). */
    @Autowired private com.yadony.api.common.customs.CustomsValuePolicy customsValuePolicy;

    @MockBean private PackageRequestService service;
    @MockBean private PriceEstimationService estimationService;
    @MockBean private UserRepository userRepository;
    @MockBean private com.yadony.api.requests.service.NegotiationService negotiationService;
    @MockBean private com.yadony.api.requests.service.PackageRequestReportService reportService;
    @MockBean private com.yadony.api.requests.service.PackageRequestInsightService insightService;

    private static final UUID SENDER_UUID = UUID.randomUUID();
    private static final UUID TRAVELER_UUID = UUID.randomUUID();

    @BeforeEach
    void setupAuth() {
        UserEntity senderEntity = new UserEntity();
        try {
            var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(senderEntity, SENDER_UUID);
        } catch (Exception e) { throw new RuntimeException(e); }
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(senderEntity));

        UserEntity travelerEntity = new UserEntity();
        try {
            var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(travelerEntity, TRAVELER_UUID);
        } catch (Exception e) { throw new RuntimeException(e); }
        when(userRepository.findByFirebaseUid("uid-traveler")).thenReturn(Optional.of(travelerEntity));
    }

    @Test
    void post_report_returns204() throws Exception {
        UUID id = UUID.randomUUID();
        mockMvc.perform(post("/package-requests/" + id + "/report")
                .with(authentication(authAs("uid-traveler", "TRAVELER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"SCAM\",\"details\":\"annonce frauduleuse\"}"))
            .andExpect(status().isNoContent());
        verify(reportService).report(eq(TRAVELER_UUID), eq(id), any());
    }

    @Test
    void post_report_missingReason_returns400() throws Exception {
        UUID id = UUID.randomUUID();
        mockMvc.perform(post("/package-requests/" + id + "/report")
                .with(authentication(authAs("uid-traveler", "TRAVELER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"details\":\"x\"}"))
            .andExpect(status().isUnprocessableEntity());
    }

    private static UsernamePasswordAuthenticationToken authAs(String uid, String role) {
        return new UsernamePasswordAuthenticationToken(
            uid, null, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private PackageRequestCreateRequest validRequest() {
        return new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), "vetements",
            "Cadeau", new BigDecimal("28.00"), null,
            "10e", "Plateau",
            true, java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE)
        , List.of(), null);
    }

    private PackageRequestResponse fakeResponse(UUID id) {
        return new PackageRequestResponse(
            id, SENDER_UUID,
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), ParcelSize.SMALL,
            com.yadony.api.matching.TransportMode.PLANE,
            "vetements",
            "Cadeau", new BigDecimal("25"), null,
            "10e", "Plateau",
            PackageRequestStatus.OPEN, LocalDateTime.now(),
            true,
            java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE),
            new BigDecimal("28.00")
        , List.of(), null, null);
    }

    @Test
    void post_create_returns201() throws Exception {
        UUID newId = UUID.randomUUID();
        when(service.create(eq(SENDER_UUID), any())).thenReturn(fakeResponse(newId));

        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(validRequest())))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.id").value(newId.toString()))
            .andExpect(jsonPath("$.senderIncidentCount").doesNotExist())
            .andExpect(jsonPath("$.status").value("OPEN"));
    }

    @Test
    void post_create_withoutDesiredDate_returns201_flexibleDate() throws Exception {
        UUID newId = UUID.randomUUID();
        PackageRequestResponse base = fakeResponse(newId);
        PackageRequestResponse flexible = new PackageRequestResponse(
            newId, SENDER_UUID, "Paris", "Dakar",
            null, 0,
            new BigDecimal("5"), ParcelSize.SMALL,
            com.yadony.api.matching.TransportMode.PLANE,
            "vetements", "Cadeau", new BigDecimal("25"), null, "10e", "Plateau",
            PackageRequestStatus.OPEN, base.createdAt(), true,
            java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE),
            new BigDecimal("28.00"), List.of(), null, null);
        org.mockito.ArgumentCaptor<PackageRequestCreateRequest> captor =
            org.mockito.ArgumentCaptor.forClass(PackageRequestCreateRequest.class);
        when(service.create(eq(SENDER_UUID), captor.capture())).thenReturn(flexible);

        // Corps sans desiredDate ni dateToleranceDays : « Date flexible ».
        String body = """
            {"departureCity":"Paris","arrivalCity":"Dakar","weightKg":5,
             "contentCategory":"vetements","totalBudgetEur":28.00,"negotiable":true,
             "acceptedPaymentMethods":["STRIPE"]}
            """;
        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.id").value(newId.toString()))
            // NON_NULL global : une date nulle est omise du JSON.
            .andExpect(jsonPath("$.desiredDate").doesNotExist());

        org.assertj.core.api.Assertions.assertThat(captor.getValue().desiredDate()).isNull();
        org.assertj.core.api.Assertions.assertThat(captor.getValue().dateToleranceDays()).isNull();
    }

    @Test
    void post_create_desiredDateInPast_returns4xx() throws Exception {
        String body = """
            {"departureCity":"Paris","arrivalCity":"Dakar","desiredDate":"2020-01-01","dateToleranceDays":2,
             "weightKg":5,"contentCategory":"vetements","totalBudgetEur":28.00,"negotiable":true,
             "acceptedPaymentMethods":["STRIPE"]}
            """;
        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
            .andExpect(status().is4xxClientError());
    }

    @Test
    void post_create_withoutSenderRole_returns403() throws Exception {
        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-traveler", "TRAVELER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(validRequest())))
            .andExpect(status().isForbidden());
    }

    @Test
    void post_create_unauthenticated_returns401() throws Exception {
        mockMvc.perform(post("/package-requests")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(validRequest())))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void get_findMine_returnsPage() throws Exception {
        var pageable = org.springframework.data.domain.PageRequest.of(0, 20);
        when(service.findMine(eq(SENDER_UUID), any()))
            .thenReturn(new PageImpl<>(List.of(fakeResponse(UUID.randomUUID())), pageable, 1));

        mockMvc.perform(get("/package-requests/me")
                .with(authentication(authAs("uid-sender", "SENDER"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.content[0].status").value("OPEN"));
    }

    @Test
    void get_search_returnsPage() throws Exception {
        var searchResp = new PackageRequestSearchResponse(
            UUID.randomUUID(), "Paris", "Dakar",
            new BigDecimal("48.85"), new BigDecimal("2.35"),
            new BigDecimal("14.69"), new BigDecimal("-17.44"),
            LocalDate.now().plusDays(5), 2,
            new BigDecimal("5"), ParcelSize.SMALL,
            com.yadony.api.matching.TransportMode.PLANE,
            "vetements",
            new BigDecimal("25"), true, null, "10e", "Plateau",
            new PackageRequestSearchResponse.SenderPublicProfile(
                UUID.randomUUID(), "Sender", 4.5, 12, true, false, null),
            java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE)
        , List.of(), false, false, null, null, null, "EUR",
            java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.CASH),
            new BigDecimal("28.00"), null, null, null);
        var pageable = org.springframework.data.domain.PageRequest.of(0, 20);
        when(service.search(any(), any(), any())).thenReturn(new PageImpl<>(List.of(searchResp), pageable, 1));

        mockMvc.perform(get("/package-requests")
                .param("departure", "Paris")
                .param("arrival", "Dakar")
                .with(authentication(authAs("uid-traveler", "TRAVELER"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.content[0].departureCity").value("Paris"))
            .andExpect(jsonPath("$.content[0].negotiable").value(true))
            .andExpect(jsonPath("$.content[0].acceptedPaymentMethods[0]").value("STRIPE"));
    }

    @Test
    void get_search_firmRequest_exposesNegotiableFalse() throws Exception {
        var searchResp = new PackageRequestSearchResponse(
            UUID.randomUUID(), "Paris", "Dakar",
            new BigDecimal("48.85"), new BigDecimal("2.35"),
            new BigDecimal("14.69"), new BigDecimal("-17.44"),
            LocalDate.now().plusDays(5), 2,
            new BigDecimal("5"), ParcelSize.SMALL,
            com.yadony.api.matching.TransportMode.PLANE,
            "vetements",
            new BigDecimal("25"), false, null, "10e", "Plateau",
            new PackageRequestSearchResponse.SenderPublicProfile(
                UUID.randomUUID(), "Sender", 4.5, 12, true, false, null),
            java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE)
        , List.of(), false, false, null, null, null, "EUR",
            java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.CASH),
            new BigDecimal("28.00"), null, null, null);
        var pageable = org.springframework.data.domain.PageRequest.of(0, 20);
        when(service.search(any(), any(), any())).thenReturn(new PageImpl<>(List.of(searchResp), pageable, 1));

        mockMvc.perform(get("/package-requests")
                .param("departure", "Paris")
                .param("arrival", "Dakar")
                .with(authentication(authAs("uid-traveler", "TRAVELER"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.content[0].negotiable").exists())
            .andExpect(jsonPath("$.content[0].negotiable").value(false));
    }

    @Test
    void get_search_exposesCallerNegotiation_andOmitsItWhenAbsent() throws Exception {
        var base = new PackageRequestSearchResponse(
            UUID.randomUUID(), "Paris", "Dakar",
            new BigDecimal("48.85"), new BigDecimal("2.35"),
            new BigDecimal("14.69"), new BigDecimal("-17.44"),
            LocalDate.now().plusDays(5), 2,
            new BigDecimal("5"), ParcelSize.SMALL,
            com.yadony.api.matching.TransportMode.PLANE,
            "vetements",
            new BigDecimal("25"), true, null, "10e", "Plateau",
            new PackageRequestSearchResponse.SenderPublicProfile(
                UUID.randomUUID(), "Sender", 4.5, 12, true, false, null),
            java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE)
        , List.of(), false, false, null, null, null, "EUR",
            java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.CASH),
            new BigDecimal("28.00"), null, null, null);
        UUID threadId = UUID.randomUUID();
        var withNegotiation = base.withMyNegotiation(new PackageRequestSearchResponse.MyNegotiation(
            threadId, com.yadony.api.requests.entity.NegotiationThreadStatus.OPEN, true));
        var pageable = org.springframework.data.domain.PageRequest.of(0, 20);
        when(service.search(any(), any(), any()))
            .thenReturn(new PageImpl<>(List.of(withNegotiation, base), pageable, 2));

        mockMvc.perform(get("/package-requests")
                .with(authentication(authAs("uid-traveler", "TRAVELER"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.content[0].myNegotiation.threadId").value(threadId.toString()))
            .andExpect(jsonPath("$.content[0].myNegotiation.status").value("OPEN"))
            .andExpect(jsonPath("$.content[0].myNegotiation.myTurn").value(true))
            .andExpect(jsonPath("$.content[1].myNegotiation").doesNotExist());
    }

    @Test
    void delete_cancel_returns204() throws Exception {
        UUID id = UUID.randomUUID();
        mockMvc.perform(delete("/package-requests/" + id)
                .with(authentication(authAs("uid-sender", "SENDER"))))
            .andExpect(status().isNoContent());
    }

    @Test
    void error_returnsProblemDetailContentType() throws Exception {
        when(service.getById(eq(SENDER_UUID), any()))
            .thenThrow(new ResponseStatusException(NOT_FOUND, "request/not-found"));

        mockMvc.perform(get("/package-requests/" + UUID.randomUUID())
                .with(authentication(authAs("uid-sender", "SENDER"))))
            .andExpect(status().isNotFound())
            .andExpect(content().contentType("application/problem+json"))
            .andExpect(jsonPath("$.type").value(org.hamcrest.Matchers.endsWith("request/not-found")));
    }

    private PackageRequestCreateRequest requestWithModeAndItemSize(String transportMode, String itemSize) {
        return new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), "vetements",
            "Cadeau", new BigDecimal("28.00"), null,
            "10e", "Plateau",
            true, java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE),
            List.of(), null, null, null, transportMode, itemSize);
    }

    /** Clé toujours présente : null = pas de taille, clé absente serait lue comme une ancienne donnée. */
    @Test
    void response_alwaysSerializesItemSize() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.getById(eq(SENDER_UUID), eq(id))).thenReturn(fakeResponse(id));

        mockMvc.perform(get("/package-requests/" + id)
                .with(authentication(authAs("uid-sender", "SENDER"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$", org.hamcrest.Matchers.hasKey("itemSize")))
            .andExpect(jsonPath("$.itemSize").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void response_serializesItemSizeName() throws Exception {
        UUID id = UUID.randomUUID();
        PackageRequestResponse base = fakeResponse(id);
        when(service.getById(eq(SENDER_UUID), eq(id))).thenReturn(new PackageRequestResponse(
            base.id(), base.senderId(), base.departureCity(), base.arrivalCity(), base.desiredDate(),
            base.dateToleranceDays(), base.weightKg(), base.parcelSize(), base.transportMode(),
            base.contentCategory(), base.description(), base.targetPriceEur(), base.photoUrl(),
            base.pickupNeighborhood(), base.deliveryNeighborhood(), base.status(), base.createdAt(),
            base.negotiable(), base.acceptedPaymentMethods(), base.grossPriceEur(), base.photos(),
            base.viewerThreadId(), base.viewerThreadStatus(), base.promoCode(), base.currency(),
            base.availablePaymentMethods(), base.convertedDisplayPrice(), base.convertedCurrency(),
            base.moderationRemoved(), base.commissionGridId(), "XL"));

        mockMvc.perform(get("/package-requests/" + id)
                .with(authentication(authAs("uid-sender", "SENDER"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.itemSize").value("XL"));
    }

    /** Taille inconnue : refus Bean Validation (422 du projet, avec « violations »), service non appelé. */
    @Test
    void create_itemSizeXXL_rejected422() throws Exception {
        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(requestWithModeAndItemSize("CAR", "XXL"))))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.type").value("https://yadony.app/errors/validation"))
            .andExpect(jsonPath("$.violations.itemSize").exists());
        verify(service, org.mockito.Mockito.never()).create(any(), any());
    }

    @Test
    void create_withItemSizeM_reachesService() throws Exception {
        UUID newId = UUID.randomUUID();
        when(service.create(eq(SENDER_UUID), any())).thenReturn(fakeResponse(newId));

        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(requestWithModeAndItemSize("CAR", "M"))))
            .andExpect(status().isCreated());
        verify(service).create(eq(SENDER_UUID), argThat(r -> "M".equals(r.itemSize())));
    }

    /** Ancienne app : aucun champ taille dans le corps JSON, la demande passe comme avant. */
    @Test
    void create_withoutItemSizeKey_accepted() throws Exception {
        UUID newId = UUID.randomUUID();
        when(service.create(eq(SENDER_UUID), any())).thenReturn(fakeResponse(newId));
        String legacyBody = "{\"departureCity\":\"Paris\",\"arrivalCity\":\"Dakar\","
            + "\"weightKg\":5,\"contentCategory\":\"vetements\",\"totalBudgetEur\":28.0,"
            + "\"negotiable\":true,\"acceptedPaymentMethods\":[\"STRIPE\"]}";

        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(legacyBody))
            .andExpect(status().isCreated());
        verify(service).create(eq(SENDER_UUID), argThat(r -> r.itemSize() == null && r.transportMode() == null));
    }

    /** Modification : « NONE » (effacement explicite) passe la validation et atteint le service. */
    @Test
    void put_update_itemSizeNone_reachesService() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.update(eq(SENDER_UUID), eq(id), any())).thenReturn(fakeResponse(id));

        mockMvc.perform(put("/package-requests/" + id)
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(requestWithModeAndItemSize("CAR", "NONE"))))
            .andExpect(status().isOk());
        verify(service).update(eq(SENDER_UUID), eq(id), argThat(r -> "NONE".equals(r.itemSize())));
    }

    @Test
    void quote_transportModeCar_budget900_returns200() throws Exception {
        when(service.quote(eq(SENDER_UUID), eq(new BigDecimal("900")), any(), any(), eq("CAR")))
            .thenReturn(new com.yadony.api.requests.dto.NegotiationQuoteResponse(
                new BigDecimal("803.57"), new BigDecimal("0.12"), new BigDecimal("96.43"),
                new BigDecimal("900.00"), false, null, false, null, null, null));

        mockMvc.perform(get("/package-requests/quote")
                .param("budgetEur", "900")
                .param("transportMode", "CAR")
                .with(authentication(authAs("uid-sender", "SENDER"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalEur").value(900.00));
    }

    /** Ancienne app : pas de transportMode dans l'URL, le service reçoit null (plafond 560 € conservé). */
    @Test
    void quote_withoutTransportMode_passesNullToService() throws Exception {
        when(service.quote(eq(SENDER_UUID), eq(new BigDecimal("40")), any(), any(), isNull()))
            .thenReturn(new com.yadony.api.requests.dto.NegotiationQuoteResponse(
                new BigDecimal("35.71"), new BigDecimal("0.12"), new BigDecimal("4.29"),
                new BigDecimal("40.00"), false, null, false, null, null, null));

        mockMvc.perform(get("/package-requests/quote")
                .param("budgetEur", "40")
                .with(authentication(authAs("uid-sender", "SENDER"))))
            .andExpect(status().isOk());
        verify(service).quote(eq(SENDER_UUID), eq(new BigDecimal("40")), any(), any(), isNull());
    }

    @Test
    void get_estimate_returnsEstimate() throws Exception {
        when(estimationService.estimate(eq("Paris"), eq("Dakar"), any(), eq("EUR")))
            .thenReturn(new PriceEstimateResponse(new BigDecimal("85"), new BigDecimal("115"), "HIGH", 15, "EUR"));

        mockMvc.perform(get("/package-requests/estimate")
                .param("from", "Paris")
                .param("to", "Dakar")
                .param("weight", "5")
                .with(authentication(authAs("uid-sender", "SENDER"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.confidence").value("HIGH"));
    }

    @Test
    void get_byId_returns200() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.getById(eq(SENDER_UUID), eq(id))).thenReturn(fakeResponse(id));

        mockMvc.perform(get("/package-requests/" + id)
                .with(authentication(authAs("uid-sender", "SENDER"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(id.toString()));
    }

    @Test
    void get_byId_recordsViewForCaller() throws Exception {
        UUID id = UUID.randomUUID();
        PackageRequestResponse response = fakeResponse(id);
        when(service.getById(TRAVELER_UUID, id)).thenReturn(response);

        mockMvc.perform(get("/package-requests/" + id)
                .with(authentication(authAs("uid-traveler", "TRAVELER"))))
            .andExpect(status().isOk());

        verify(insightService).recordView(TRAVELER_UUID, response);
    }

    private PackageRequestCreateRequest requestWithWeight(String weightKg) {
        return new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal(weightKg), "vetements",
            "Cadeau", new BigDecimal("28.00"), null,
            "10e", "Plateau",
            true, java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE)
        , List.of(), null);
    }

    /** STAGING-M : 32 kg est la borne haute commune DTO / app / base (V291). */
    @Test
    void post_create_weight32_returns201() throws Exception {
        UUID newId = UUID.randomUUID();
        when(service.create(eq(SENDER_UUID), any())).thenReturn(fakeResponse(newId));

        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(requestWithWeight("32.0"))))
            .andExpect(status().isCreated());
        verify(service).create(eq(SENDER_UUID), argThat(r -> r.weightKg().compareTo(new BigDecimal("32")) == 0));
    }

    /**
     * V380 : le DTO borne au maximum technique (999 999,99 kg, NUMERIC(8,2)) ; les 32 kg de l'avion
     * et de « peu importe » sont appliqués au service (WeightLimits, 422 weight-too-heavy, testé dans
     * PackageRequestServiceTest), le service étant mocké ici. Au-delà : refus Bean Validation (422 du
     * projet), le service n'est pas appelé.
     */
    @Test
    void post_create_weight1000000_rejected422() throws Exception {
        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(requestWithWeight("1000000.00"))))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.violations.weightKg").exists());
        verify(service, org.mockito.Mockito.never()).create(any(), any());
    }

    /** V380 : 999 999,99 kg (maximum technique) passe la validation du DTO et atteint le service. */
    @Test
    void post_create_weight999999_99_passesValidation() throws Exception {
        UUID newId = UUID.randomUUID();
        when(service.create(eq(SENDER_UUID), any())).thenReturn(fakeResponse(newId));

        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(requestWithWeight("999999.99"))))
            .andExpect(status().isCreated());
        verify(service).create(eq(SENDER_UUID),
            argThat(r -> r.weightKg().compareTo(new BigDecimal("999999.99")) == 0));
    }

    /** Le 422 weight-too-heavy du service sort en ProblemDetail avec son code (pas une 500). */
    @Test
    void post_create_serviceWeightTooHeavy_returnsProblemDetail422() throws Exception {
        when(service.create(eq(SENDER_UUID), any())).thenThrow(
            com.yadony.api.common.YadonyBusinessException.localized(
                org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY, "weight-too-heavy",
                "problem.weight-too-heavy", "32"));

        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(requestWithWeight("33"))))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.code").value("weight-too-heavy"));
    }

    /** Mode de transport inconnu : refus Bean Validation (422 validation), le service n'est pas appelé. */
    @Test
    void post_create_unknownTransportMode_returns422Validation() throws Exception {
        PackageRequestCreateRequest req = new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), "vetements",
            "Cadeau", new BigDecimal("28.00"), null,
            "10e", "Plateau",
            true, java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE),
            List.of(), null, null, null, "SHIP");

        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.type").value("https://yadony.app/errors/validation"))
            .andExpect(jsonPath("$.violations.transportMode").exists());
        verify(service, org.mockito.Mockito.never()).create(any(), any());
    }

    /** « ANY » (peu importe) et les modes connus passent la validation du DTO. */
    @Test
    void post_create_anyTransportMode_returns201() throws Exception {
        UUID newId = UUID.randomUUID();
        when(service.create(eq(SENDER_UUID), any())).thenReturn(fakeResponse(newId));
        String body = objectMapper.writeValueAsString(new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), "vetements",
            "Cadeau", new BigDecimal("28.00"), null,
            "10e", "Plateau",
            true, java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE),
            List.of(), null, null, null, "ANY"));

        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
            .andExpect(status().isCreated());
        verify(service).create(eq(SENDER_UUID), argThat(r -> "ANY".equals(r.transportMode())));
    }

    @Test
    void put_update_weight32_returns200() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.update(eq(SENDER_UUID), eq(id), any())).thenReturn(fakeResponse(id));

        mockMvc.perform(put("/package-requests/" + id)
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(requestWithWeight("32.0"))))
            .andExpect(status().isOk());
    }

    @Test
    void put_update_weight1000000_rejected422() throws Exception {
        UUID id = UUID.randomUUID();
        mockMvc.perform(put("/package-requests/" + id)
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(requestWithWeight("1000000.00"))))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.violations.weightKg").exists());
        verify(service, org.mockito.Mockito.never()).update(any(), any(), any());
    }

    @Test
    void put_update_returns200() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.update(eq(SENDER_UUID), eq(id), any())).thenReturn(fakeResponse(id));

        var req = new com.yadony.api.requests.dto.PackageRequestCreateRequest(
            "Paris", "Dakar", LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), "vetements", "desc",
            new BigDecimal("28.00"), null, "10e", "Plateau",
            true, java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE), List.of(), null);

        mockMvc.perform(put("/package-requests/" + id)
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(id.toString()));
    }

    @Test
    void get_listThreads_returnsList() throws Exception {
        UUID id = UUID.randomUUID();
        when(negotiationService.listForRequest(eq(SENDER_UUID), eq(id))).thenReturn(java.util.List.of());

        mockMvc.perform(get("/package-requests/" + id + "/threads")
                .with(authentication(authAs("uid-sender", "SENDER"))))
            .andExpect(status().isOk());
    }

    @Test
    void post_completeDetails_returns200() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.completeDetails(eq(SENDER_UUID), eq(id), any(), any()))
            .thenReturn(fakeResponse(id));

        var req = new com.yadony.api.requests.dto.PackageRequestCompleteDetailsRequest(
            "Mamadou Diallo",
            "+221771234567",
            "Dakar"
        );

        mockMvc.perform(post("/package-requests/" + id + "/complete-details")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(id.toString()));
    }

    @Test
    void post_completeDetails_withoutCity_returns200() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.completeDetails(eq(SENDER_UUID), eq(id), any(), any()))
            .thenReturn(fakeResponse(id));

        var req = new com.yadony.api.requests.dto.PackageRequestCompleteDetailsRequest(
            "Fatou Diop",
            "+221771234567",
            null
        );

        mockMvc.perform(post("/package-requests/" + id + "/complete-details")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(id.toString()));
    }

    @Test
    void post_completeDetails_withXForwardedFor_passesClientIp() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.completeDetails(eq(SENDER_UUID), eq(id), any(), any()))
            .thenReturn(fakeResponse(id));

        var req = new com.yadony.api.requests.dto.PackageRequestCompleteDetailsRequest(
            "Mamadou Diallo",
            "+221771234567",
            "Dakar"
        );

        mockMvc.perform(post("/package-requests/" + id + "/complete-details")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .header("X-Forwarded-For", "1.2.3.4, 5.6.7.8")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
            .andExpect(status().isOk());
    }

    @Test
    void get_search_withLocationParams_returnsPage() throws Exception {
        var pageable = org.springframework.data.domain.PageRequest.of(0, 20);
        when(service.searchNearMe(any(), any(), any(), any(), anyDouble(), any()))
            .thenReturn(new org.springframework.data.domain.PageImpl<>(java.util.List.of(), pageable, 0));

        mockMvc.perform(get("/package-requests")
                .param("departure", "Paris")
                .param("arrival", "Dakar")
                .param("lat", "48.85")
                .param("lng", "2.35")
                .param("radiusKm", "30.0")
                .with(authentication(authAs("uid-traveler", "TRAVELER"))))
            .andExpect(status().isOk());
    }

    // ─── Task 3 — filtre urgent ──────────────────────────────────────────────────

    /**
     * {@code PackageRequestService} est {@code @MockBean} dans cette classe (test de câblage
     * du contrôleur, pas d'intégration DB réelle — cf. {@code AnnouncementControllerIntegrationTest}
     * pour l'équivalent avec une vraie base). On ne peut donc pas « seeder » des demandes réelles
     * et observer un filtrage SQL ici : on vérifie plutôt que le contrôleur construit bien la
     * Specification qui restreint aux demandes imminentes — {@code urgent(thresholdDays)} — quand
     * {@code urgent=true}, et ne l'applique pas sinon. Le filtrage réel (SQL + calcul du champ
     * {@code urgent} sur le DTO) est couvert par {@code PackageRequestSpecificationsTest} et
     * {@code PackageRequestServiceTest} (mapper réel).
     */
    @Test
    void search_urgentTrue_returnsOnlyImminentRequests() throws Exception {
        var pageable = org.springframework.data.domain.PageRequest.of(0, 20);
        when(service.search(any(), any(), any()))
            .thenReturn(new PageImpl<>(List.of(), pageable, 0));

        try (var specMock = org.mockito.Mockito.mockStatic(
                com.yadony.api.requests.specification.PackageRequestSpecifications.class,
                org.mockito.Mockito.CALLS_REAL_METHODS)) {
            mockMvc.perform(get("/package-requests")
                    .param("urgent", "true")
                    .with(authentication(authAs("uid-traveler", "TRAVELER"))))
                .andExpect(status().isOk());

            // yadony.urgency.threshold-days = 3 dans application-test.yml
            specMock.verify(() ->
                com.yadony.api.requests.specification.PackageRequestSpecifications.urgent(3));
        }
    }

    @Test
    void search_urgentNotSet_doesNotApplyUrgentSpecification() throws Exception {
        var pageable = org.springframework.data.domain.PageRequest.of(0, 20);
        when(service.search(any(), any(), any()))
            .thenReturn(new PageImpl<>(List.of(), pageable, 0));

        try (var specMock = org.mockito.Mockito.mockStatic(
                com.yadony.api.requests.specification.PackageRequestSpecifications.class,
                org.mockito.Mockito.CALLS_REAL_METHODS)) {
            mockMvc.perform(get("/package-requests")
                    .with(authentication(authAs("uid-traveler", "TRAVELER"))))
                .andExpect(status().isOk());

            specMock.verify(() -> com.yadony.api.requests.specification.PackageRequestSpecifications.urgent(anyInt()),
                org.mockito.Mockito.never());
        }
    }

    @Test
    void get_search_exposesUrgentFieldFromMapper() throws Exception {
        var searchResp = new PackageRequestSearchResponse(
            UUID.randomUUID(), "Paris", "Dakar",
            new BigDecimal("48.85"), new BigDecimal("2.35"),
            new BigDecimal("14.69"), new BigDecimal("-17.44"),
            LocalDate.now().plusDays(2), 2,
            new BigDecimal("5"), ParcelSize.SMALL,
            com.yadony.api.matching.TransportMode.PLANE,
            "vetements",
            new BigDecimal("25"), true, null, "10e", "Plateau",
            new PackageRequestSearchResponse.SenderPublicProfile(
                UUID.randomUUID(), "Sender", 4.5, 12, true, false, null),
            java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE)
        , List.of(), false, true, null, null, null, "EUR",
            java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.CASH),
            new BigDecimal("28.00"), null, null, null);
        var pageable = org.springframework.data.domain.PageRequest.of(0, 20);
        when(service.search(any(), any(), any())).thenReturn(new PageImpl<>(List.of(searchResp), pageable, 1));

        mockMvc.perform(get("/package-requests")
                .with(authentication(authAs("uid-traveler", "TRAVELER"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.content[0].urgent").value(true));
    }

    // ─── Task 13 — nouveaux cas IT ──────────────────────────────────────────────

    /**
     * Cas 1 : demande sans budget → 422 avec code "target-price-required"
     * Rule: PackageRequestService.createAndReturnEntity checks !negotiable && totalBudgetEur == null
     */
    @Test
    void post_create_firmWithoutBudget_returns422_withExpectedCode() throws Exception {
        PackageRequestCreateRequest req = new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), "vetements",
            "Cadeau", null,  // pas de budget
            null,            // photoUrl
            "10e", "Plateau",
            false,  // non négociable — budget requis
            java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE)
        , List.of(), null);

        when(service.create(eq(SENDER_UUID), any()))
            .thenThrow(new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
                "request/target-price-required"));

        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(content().contentType("application/problem+json"))
            .andExpect(jsonPath("$.type").value(org.hamcrest.Matchers.endsWith("request/target-price-required")));
    }

    /**
     * Cas 2 : création avec acceptedPaymentMethods non vide → 201 et la valeur est persistée.
     * On vérifie que le champ acceptedPaymentMethods est renvoyé dans la réponse.
     */
    @Test
    void post_create_withPaymentMethods_returns201_andMethodsPersisted() throws Exception {
        UUID newId = UUID.randomUUID();
        // Response avec STRIPE + CASH
        PackageRequestResponse responseWithMethods = new PackageRequestResponse(
            newId, SENDER_UUID,
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), ParcelSize.SMALL,
            com.yadony.api.matching.TransportMode.PLANE,
            "vetements",
            "Cadeau", new BigDecimal("25"), null,
            "10e", "Plateau",
            PackageRequestStatus.OPEN, LocalDateTime.now(),
            true,
            java.util.EnumSet.of(
                com.yadony.api.payments.cash.PaymentMethod.STRIPE,
                com.yadony.api.payments.cash.PaymentMethod.CASH),
            new BigDecimal("28.00")
        , List.of(), null, null);
        when(service.create(eq(SENDER_UUID), any())).thenReturn(responseWithMethods);

        PackageRequestCreateRequest req = new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), "vetements",
            "Cadeau", new BigDecimal("28.00"), null,
            "10e", "Plateau",
            true,
            java.util.EnumSet.of(
                com.yadony.api.payments.cash.PaymentMethod.STRIPE,
                com.yadony.api.payments.cash.PaymentMethod.CASH)
        , List.of(), null);

        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.id").value(newId.toString()))
            .andExpect(jsonPath("$.acceptedPaymentMethods").isArray())
            .andExpect(jsonPath("$.acceptedPaymentMethods",
                org.hamcrest.Matchers.hasItems("STRIPE", "CASH")));
    }

    /**
     * Un budget de 30 000 F CFA passe le garde-fou du DTO. Avant, {@code @DecimalMax("560.0")}
     * était lu en euros quelle que soit la devise : toute demande en franc CFA finissait en
     * 422 « Validation failed » avant même d'atteindre le service, et l'app affichait
     * « Erreur réseau ». Le plafond réel (560 € mis à l'échelle) vit dans le service.
     */
    @Test
    void post_create_cfaBudget_passesDtoGuard_returns201() throws Exception {
        UUID newId = UUID.randomUUID();
        PackageRequestResponse response = new PackageRequestResponse(
            newId, SENDER_UUID,
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), ParcelSize.SMALL,
            com.yadony.api.matching.TransportMode.PLANE,
            "vetements",
            "Cadeau", new BigDecimal("26786"), null,
            "10e", "Plateau",
            PackageRequestStatus.OPEN, LocalDateTime.now(),
            false,
            java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH),
            new BigDecimal("30000")
        , List.of(), null, null);
        when(service.create(eq(SENDER_UUID), any())).thenReturn(response);

        PackageRequestCreateRequest req = new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), "vetements",
            "Cadeau", new BigDecimal("30000"), null,
            "10e", "Plateau",
            false,
            java.util.EnumSet.of(
                com.yadony.api.payments.cash.PaymentMethod.STRIPE,
                com.yadony.api.payments.cash.PaymentMethod.CASH),
            List.of(), null, null, "XOF");

        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.id").value(newId.toString()));
    }

    // ─── Task 3 : publish() tests ──────────────────────────────────────────────

    @Test
    void post_publish_ownDraft_returns200() throws Exception {
        UUID draftId = UUID.randomUUID();
        PackageRequestResponse draftResponse = new PackageRequestResponse(
            draftId, SENDER_UUID,
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), ParcelSize.SMALL,
            com.yadony.api.matching.TransportMode.PLANE,
            "vetements",
            "Cadeau", new BigDecimal("25"), null,
            "10e", "Plateau",
            PackageRequestStatus.OPEN, LocalDateTime.now(),
            true,
            java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE),
            new BigDecimal("28.00")
        , List.of(), null, null);
        when(service.publish(eq(SENDER_UUID), eq(draftId))).thenReturn(draftResponse);

        mockMvc.perform(post("/package-requests/" + draftId + "/publish")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("OPEN"));
    }

    @Test
    void post_publish_othersDraft_returns404() throws Exception {
        UUID otherId = UUID.randomUUID();
        when(service.publish(eq(SENDER_UUID), eq(otherId)))
            .thenThrow(new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND, "request/not-found"));

        mockMvc.perform(post("/package-requests/" + otherId + "/publish")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().isNotFound());
    }

    // ─── Task 6 : unpublish() tests ────────────────────────────────────────────

    @Test
    void post_unpublish_ownOpenRequest_returns200WithDraft() throws Exception {
        UUID requestId = UUID.randomUUID();
        PackageRequestResponse response = new PackageRequestResponse(
            requestId, SENDER_UUID,
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), ParcelSize.SMALL,
            com.yadony.api.matching.TransportMode.PLANE,
            "vetements",
            "Cadeau", new BigDecimal("25"), null,
            "10e", "Plateau",
            PackageRequestStatus.DRAFT, LocalDateTime.now(),
            true,
            java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE),
            new BigDecimal("28.00")
        , List.of(), null, null);
        when(service.unpublish(eq(SENDER_UUID), eq(requestId))).thenReturn(response);

        mockMvc.perform(post("/package-requests/" + requestId + "/unpublish")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("DRAFT"));
    }

    @Test
    void post_unpublish_othersRequest_returns403() throws Exception {
        UUID otherId = UUID.randomUUID();
        when(service.unpublish(eq(SENDER_UUID), eq(otherId)))
            .thenThrow(new ResponseStatusException(FORBIDDEN, "request/forbidden"));

        mockMvc.perform(post("/package-requests/" + otherId + "/unpublish")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().isForbidden());
    }

    // ─── Valeur estimée du colis (signature du risque de saisie douanière) ─────

    private static final String BODY_WITH_PARCEL_VALUE = """
        {"departureCity":"Paris","arrivalCity":"Dakar","weightKg":5,"contentCategory":"vetements",
         "totalBudgetEur":28.00,"negotiable":true,"acceptedPaymentMethods":["STRIPE"]%s}
        """;

    /** Copie du détail portant une valeur du colis (trois champs ajoutés en fin de record). */
    private static PackageRequestResponse withParcelValue(PackageRequestResponse b, String value, String currency,
                                                          boolean high) {
        return new PackageRequestResponse(
            b.id(), b.senderId(), b.departureCity(), b.arrivalCity(), b.desiredDate(), b.dateToleranceDays(),
            b.weightKg(), b.parcelSize(), b.transportMode(), b.contentCategory(), b.description(),
            b.targetPriceEur(), b.photoUrl(), b.pickupNeighborhood(), b.deliveryNeighborhood(), b.status(),
            b.createdAt(), b.negotiable(), b.acceptedPaymentMethods(), b.grossPriceEur(), b.photos(),
            b.viewerThreadId(), b.viewerThreadStatus(), b.promoCode(), b.currency(), b.availablePaymentMethods(),
            b.convertedDisplayPrice(), b.convertedCurrency(), b.moderationRemoved(), b.commissionGridId(),
            b.itemSize(), b.lengthCm(), b.widthCm(), b.heightCm(), b.volumeM3(),
            new BigDecimal(value), currency, high);
    }

    @Test
    void post_create_parcelValueFields_reachService() throws Exception {
        when(service.create(eq(SENDER_UUID), any())).thenReturn(fakeResponse(UUID.randomUUID()));

        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY_WITH_PARCEL_VALUE.formatted(
                    ",\"parcelValue\":750.50,\"parcelValueCurrency\":\"EUR\",\"customsRiskAcknowledged\":true")))
            .andExpect(status().isCreated());

        verify(service).create(eq(SENDER_UUID), argThat(r -> r.parcelValue() != null
            && r.parcelValue().compareTo(new BigDecimal("750.50")) == 0
            && "EUR".equals(r.parcelValueCurrency())
            && Boolean.TRUE.equals(r.customsRiskAcknowledged())));
    }

    @Test
    void post_create_highValueWithoutAck_returns422ProblemJson() throws Exception {
        when(service.create(eq(SENDER_UUID), any())).thenAnswer(inv -> {
            PackageRequestCreateRequest received = inv.getArgument(1);
            customsValuePolicy.requireAcknowledgement(
                customsValuePolicy.assess(received.parcelValue(), "EUR"), received.customsRiskAcknowledged());
            throw new AssertionError("la règle douane aurait dû refuser " + received.parcelValue());
        });

        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY_WITH_PARCEL_VALUE.formatted(",\"parcelValue\":750.00")))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.code").value("customs-risk-not-acknowledged"))
            .andExpect(jsonPath("$.status").value(422))
            .andExpect(jsonPath("$.type").value(org.hamcrest.Matchers.endsWith("/customs-risk-not-acknowledged")))
            .andExpect(jsonPath("$.detail").value(
                "Pour un colis de plus de 500 €, vous devez cocher la case sur le risque de saisie douanière."));
    }

    /** Trois décimales : refus Bean Validation (la colonne NUMERIC(14,2) arrondirait), service jamais appelé. */
    @Test
    void post_create_parcelValueWithThreeDecimals_rejected422() throws Exception {
        mockMvc.perform(post("/package-requests")
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY_WITH_PARCEL_VALUE.formatted(
                    ",\"parcelValue\":500.004,\"customsRiskAcknowledged\":true")))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.type").value("https://yadony.app/errors/validation"))
            .andExpect(jsonPath("$.violations.parcelValue").exists());
        verify(service, org.mockito.Mockito.never()).create(any(), any());
    }

    @Test
    void put_update_parcelValueFields_reachService() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.update(eq(SENDER_UUID), eq(id), any())).thenReturn(fakeResponse(id));

        mockMvc.perform(put("/package-requests/" + id)
                .with(authentication(authAs("uid-sender", "SENDER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY_WITH_PARCEL_VALUE.formatted(",\"parcelValue\":400000,\"parcelValueCurrency\":\"XOF\"")))
            .andExpect(status().isOk());

        verify(service).update(eq(SENDER_UUID), eq(id), argThat(r -> r.parcelValue() != null
            && r.parcelValue().compareTo(new BigDecimal("400000")) == 0
            && "XOF".equals(r.parcelValueCurrency())
            && r.customsRiskAcknowledged() == null));
    }

    /** Valeur et devise toujours sérialisées (null compris) ; pastille vraie au-delà de 500 €. */
    @Test
    void response_exposesParcelValueAndHighFlag() throws Exception {
        UUID highId = UUID.randomUUID();
        UUID legacyId = UUID.randomUUID();
        when(service.getById(eq(TRAVELER_UUID), eq(highId)))
            .thenReturn(withParcelValue(fakeResponse(highId), "400000", "XOF", true));
        when(service.getById(eq(TRAVELER_UUID), eq(legacyId))).thenReturn(fakeResponse(legacyId));

        mockMvc.perform(get("/package-requests/" + highId)
                .with(authentication(authAs("uid-traveler", "TRAVELER"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.parcelValue").value(400000))
            .andExpect(jsonPath("$.parcelValueCurrency").value("XOF"))
            .andExpect(jsonPath("$.highValueParcel").value(true));

        mockMvc.perform(get("/package-requests/" + legacyId)
                .with(authentication(authAs("uid-traveler", "TRAVELER"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$", org.hamcrest.Matchers.hasKey("parcelValue")))
            .andExpect(jsonPath("$.parcelValue").value(org.hamcrest.Matchers.nullValue()))
            .andExpect(jsonPath("$", org.hamcrest.Matchers.hasKey("parcelValueCurrency")))
            .andExpect(jsonPath("$.highValueParcel").value(false));
    }

    @Test
    void get_search_exposesParcelValueAndHighFlagToTraveler() throws Exception {
        var b = new PackageRequestSearchResponse(
            UUID.randomUUID(), "Paris", "Dakar",
            new BigDecimal("48.85"), new BigDecimal("2.35"),
            new BigDecimal("14.69"), new BigDecimal("-17.44"),
            LocalDate.now().plusDays(5), 2,
            new BigDecimal("5"), ParcelSize.SMALL,
            com.yadony.api.matching.TransportMode.PLANE,
            "vetements",
            new BigDecimal("25"), true, null, "10e", "Plateau",
            new PackageRequestSearchResponse.SenderPublicProfile(
                UUID.randomUUID(), "Sender", 4.5, 12, true, false, null),
            java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE),
            List.of(), false, false, null, null, null, "EUR",
            java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.CASH),
            new BigDecimal("28.00"), null, null, null);
        var card = new PackageRequestSearchResponse(
            b.id(), b.departureCity(), b.arrivalCity(), b.departureLat(), b.departureLng(), b.arrivalLat(),
            b.arrivalLng(), b.desiredDate(), b.dateToleranceDays(), b.weightKg(), b.parcelSize(), b.transportMode(),
            b.contentCategory(), b.targetPriceEur(), b.negotiable(), b.photoUrl(), b.pickupNeighborhood(),
            b.deliveryNeighborhood(), b.sender(), b.acceptedPaymentMethods(), b.photos(), b.isFavorite(), b.urgent(),
            b.matchScore(), b.matchedTripId(), b.matchedTripDepartureDate(), b.currency(),
            b.availablePaymentMethods(), b.grossPriceEur(), b.convertedDisplayPrice(), b.convertedCurrency(),
            b.uniqueViewerCount(), b.myNegotiation(), b.commissionGridId(), b.itemSize(),
            new BigDecimal("750.00"), "EUR", true);
        var pageable = org.springframework.data.domain.PageRequest.of(0, 20);
        when(service.search(any(), any(), any())).thenReturn(new PageImpl<>(List.of(card, b), pageable, 2));

        mockMvc.perform(get("/package-requests")
                .with(authentication(authAs("uid-traveler", "TRAVELER"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.content[0].parcelValue").value(750.00))
            .andExpect(jsonPath("$.content[0].parcelValueCurrency").value("EUR"))
            .andExpect(jsonPath("$.content[0].highValueParcel").value(true))
            .andExpect(jsonPath("$.content[1]", org.hamcrest.Matchers.hasKey("parcelValue")))
            .andExpect(jsonPath("$.content[1].parcelValue").value(org.hamcrest.Matchers.nullValue()))
            .andExpect(jsonPath("$.content[1].highValueParcel").value(false));
    }
}
