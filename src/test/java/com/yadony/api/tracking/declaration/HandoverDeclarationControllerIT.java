package com.yadony.api.tracking.declaration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.disputes.DisputeEntity;
import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.matching.reception.BidRecipientLinkEntity;
import com.yadony.api.matching.reception.BidRecipientLinkRepository;
import com.yadony.api.matching.reception.ReceptionLinkStatus;
import com.yadony.api.tracking.declaration.events.DeclarationChangedEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Points d'accès des déclarations, services et base réels (PostgreSQL embarqué, toutes migrations : la remise
 * prend des verrous {@code FOR NO KEY UPDATE} que H2 ne comprend pas) : remise, livraison, liste « à confirmer »,
 * « tout reçu », litige, propriété et interrupteur.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = "yadony.handover-declarations.enabled=true")
class HandoverDeclarationControllerIT {

    private static EmbeddedPostgres postgres;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) {
            postgres.close();
        }
    }

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> true);
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired HandoverDeclarationRepository declarations;
    @Autowired BidRecipientLinkRepository recipientLinks;
    @Autowired DisputeRepository disputeRepository;
    @Autowired EntityManagerFactory entityManagerFactory;
    @Autowired ApplicationEvents events;

    private UserEntity sender;
    private UserEntity traveler;
    private UserEntity stranger;

    @BeforeEach
    void seedUsers() {
        sender = user("Awa", "Diallo", Role.SENDER);
        traveler = user("Moussa", "Traoré", Role.TRAVELER);
        stranger = user("Passant", "Inconnu", Role.SENDER);
    }

    // ── Remise ───────────────────────────────────────────────────────────────

    @Test
    void fullHandoverFlow_senderDeclares_travelerSeesPending_confirms_bidHandedOver() throws Exception {
        BidEntity bid = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);

        // L'expéditeur dit avoir remis le colis.
        JsonNode declared = body(declare(sender, bid, "HANDED_OVER")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bidId").value(bid.getId().toString()))
                .andExpect(jsonPath("$.stage").value("HANDOVER"))
                .andExpect(jsonPath("$.status").value("PENDING")));
        UUID declarationId = UUID.fromString(declared.get("id").asText());

        // Le voyageur le voit, avec de quoi reconnaître le colis.
        pending(traveler)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].declarationId").value(declarationId.toString()))
                .andExpect(jsonPath("$[0].kind").value("CONFIRM_HANDOVER"))
                .andExpect(jsonPath("$[0].bidId").value(bid.getId().toString()))
                .andExpect(jsonPath("$[0].announcementId").value(bid.getAnnouncementId().toString()))
                .andExpect(jsonPath("$[0].tripLabel").value("Paris → Dakar"))
                .andExpect(jsonPath("$[0].counterpartName").value("Awa D."))
                .andExpect(jsonPath("$[0].counterpartInitials").value("AD"))
                .andExpect(jsonPath("$[0].parcelSummary").value("Vêtements & tissus · 5 kg"))
                .andExpect(jsonPath("$[0].trackingNumber").value(bid.getTrackingNumber()))
                .andExpect(jsonPath("$[0].declaredAt").isNotEmpty())
                .andExpect(jsonPath("$[0].declarationPhotoUrl").doesNotExist());
        // L'expéditeur, lui, attend : rien à afficher.
        pending(sender).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));

        // Le voyageur confirme : le colis est remis.
        respond(traveler, declarationId, "CONFIRM")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(declarationId.toString()))
                .andExpect(jsonPath("$.status").value("CONFIRMED"));

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        pending(traveler).andExpect(jsonPath("$.length()").value(0));
        assertThat(events.stream(DeclarationChangedEvent.class)
                .filter(e -> e.bidId().equals(bid.getId())).map(DeclarationChangedEvent::status).toList())
                .containsExactly(DeclarationStatus.PENDING, DeclarationStatus.CONFIRMED);
    }

    @Test
    void declareHandedOver_twice_isIdempotent_oneOpenDeclaration() throws Exception {
        BidEntity bid = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);

        String first = body(declare(sender, bid, "HANDED_OVER").andExpect(status().isOk())).get("id").asText();
        String second = body(declare(sender, bid, "HANDED_OVER").andExpect(status().isOk())).get("id").asText();

        assertThat(second).isEqualTo(first);
        assertThat(declarations.findByBidIdAndStageAndStatus(bid.getId(), DeclarationStage.HANDOVER,
                DeclarationStatus.PENDING)).hasSize(1);
    }

    @Test
    void pendingConfirmations_setsSeenAt() throws Exception {
        assertThat(userRepository.findById(sender.getId()).orElseThrow().getPendingConfirmationsSeenAt()).isNull();

        pending(sender).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));

        assertThat(userRepository.findById(sender.getId()).orElseThrow().getPendingConfirmationsSeenAt())
                .isNotNull();
        // Les autres comptes ne sont pas touchés.
        assertThat(userRepository.findById(traveler.getId()).orElseThrow().getPendingConfirmationsSeenAt()).isNull();
    }

    @Test
    void confirmAll_happyPath_returnsAllConfirmed() throws Exception {
        AnnouncementEntity trip = announcement(LocalDate.now().plusDays(10));
        BidEntity first = bid(trip, BidStatus.ACCEPTED);
        BidEntity second = bid(trip, BidStatus.ACCEPTED);
        String id1 = body(declare(sender, first, "HANDED_OVER")).get("id").asText();
        String id2 = body(declare(sender, second, "HANDED_OVER")).get("id").asText();

        mockMvc.perform(post("/tracking/announcements/{id}/declarations/confirm-all", trip.getId())
                        .with(authentication(auth(traveler)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"declarationIds\":[\"" + id1 + "\",\"" + id2 + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value(id1))
                .andExpect(jsonPath("$[0].status").value("CONFIRMED"))
                .andExpect(jsonPath("$[1].id").value(id2))
                .andExpect(jsonPath("$[1].status").value("CONFIRMED"));

        assertThat(bidRepository.findById(first.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        assertThat(bidRepository.findById(second.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
    }

    @Test
    void confirmAll_invalidBodies_areProblemJson_never500() throws Exception {
        UUID announcementId = UUID.randomUUID();
        for (String bad : new String[]{"{}", "{\"declarationIds\":[]}", "{\"declarationIds\":[null]}",
                "{\"declarationIds\":[\"pas-un-uuid\"]}"}) {
            mockMvc.perform(post("/tracking/announcements/{id}/declarations/confirm-all", announcementId)
                            .with(authentication(auth(traveler)))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(bad))
                    .andExpect(status().is4xxClientError())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        }
    }

    /**
     * Recette du 01/12 (D-8) : une liste vide ou absente rendait l'erreur générique de validation. Elle rend le code
     * métier {@code declaration-list-empty}, traduit.
     */
    @Test
    void confirmAll_emptyOrMissingList_isDeclarationListEmpty_inFrenchAndEnglish() throws Exception {
        UUID announcementId = UUID.randomUUID();
        for (String empty : new String[]{"{\"declarationIds\":[]}", "{}"}) {
            mockMvc.perform(post("/tracking/announcements/{id}/declarations/confirm-all", announcementId)
                            .with(authentication(auth(traveler)))
                            .header("Accept-Language", "fr")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(empty))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("declaration-list-empty"))
                    .andExpect(jsonPath("$.title").value("Aucun colis à confirmer"));
            mockMvc.perform(post("/tracking/announcements/{id}/declarations/confirm-all", announcementId)
                            .with(authentication(auth(traveler)))
                            .header("Accept-Language", "en")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(empty))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("declaration-list-empty"))
                    .andExpect(jsonPath("$.title").value("No parcel to confirm"));
        }
    }

    /** Recette du 01/12 (D-7) : demande jamais acceptée, le refus le dit (et plus « n'est plus en attente »). */
    @Test
    void declareHandedOver_onARequestNeverAccepted_is422_withTheRealReason() throws Exception {
        BidEntity pendingRequest = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.PENDING);

        mockMvc.perform(post("/tracking/{bidId}/declarations", pendingRequest.getId())
                        .with(authentication(auth(sender)))
                        .header("Accept-Language", "fr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"HANDED_OVER\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("bid-not-accepted"))
                .andExpect(jsonPath("$.title").value("Demande non acceptée"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("pas été acceptée")));
        mockMvc.perform(post("/tracking/{bidId}/declarations", pendingRequest.getId())
                        .with(authentication(auth(sender)))
                        .header("Accept-Language", "en")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"HANDED_OVER\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.title").value("Request not accepted"));
    }

    /**
     * Mode de paiement de chaque colis dans la liste « à confirmer » ({@code paymentMethod}), pour les textes de l'app
     * (recette du 01/12, D-4) : valeur de la fiche du colis.
     */
    @Test
    void pendingList_carriesThePaymentMethodOfEachParcel() throws Exception {
        AnnouncementEntity trip = announcement(LocalDate.now().plusDays(10));
        BidEntity cash = bid(trip, BidStatus.ACCEPTED);
        cash.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
        bidRepository.save(cash);
        BidEntity mobileMoney = bid(trip, BidStatus.ACCEPTED);
        mobileMoney.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);
        bidRepository.save(mobileMoney);
        declare(sender, cash, "HANDED_OVER").andExpect(status().isOk());
        declare(sender, mobileMoney, "HANDED_OVER").andExpect(status().isOk());

        Map<String, JsonNode> listed = byBidId(body(pending(traveler).andExpect(status().isOk())));

        assertThat(listed.get(cash.getId().toString()).get("paymentMethod").asText()).isEqualTo("CASH");
        assertThat(listed.get(mobileMoney.getId().toString()).get("paymentMethod").asText())
                .isEqualTo("MOBILE_MONEY");
    }

    @Test
    void travelerDenies_disputeOpened_senderSeesNoticeOnce_thenAcknowledges() throws Exception {
        BidEntity bid = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
        UUID declarationId = UUID.fromString(body(declare(sender, bid, "HANDED_OVER")).get("id").asText());

        respond(traveler, declarationId, "DENY")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DENIED"));

        assertThat(events.stream(DisputeOpenedEvent.class)
                .filter(e -> e.getBidId().equals(bid.getId())).map(DisputeOpenedEvent::getType).toList())
                .containsExactly(DisputeTypes.HANDOVER_DENIED);
        // L'avis reste affiché tant qu'il n'est pas acquitté, côté expéditeur seulement.
        for (int i = 0; i < 2; i++) {
            pending(sender)
                    .andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].kind").value("HANDOVER_DENIED_NOTICE"))
                    .andExpect(jsonPath("$[0].declarationId").value(declarationId.toString()))
                    .andExpect(jsonPath("$[0].counterpartName").value("Moussa T."));
        }
        pending(traveler).andExpect(jsonPath("$.length()").value(0));

        respond(sender, declarationId, "ACKNOWLEDGE")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DENIED"));

        pending(sender).andExpect(jsonPath("$.length()").value(0));
        HandoverDeclarationEntity d = declarations.findById(declarationId).orElseThrow();
        assertThat(d.getNoticeAcknowledgedAt()).isNotNull();
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.DENIED);
    }

    @Test
    void senderWithdrawsAfterDenial_andTheTravelerCorrectsToReceived() throws Exception {
        BidEntity withdrawn = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
        UUID withdrawnId = UUID.fromString(body(declare(sender, withdrawn, "HANDED_OVER")).get("id").asText());
        respond(traveler, withdrawnId, "DENY").andExpect(status().isOk());
        respond(sender, withdrawnId, "WITHDRAW").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("WITHDRAWN"));

        BidEntity corrected = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
        UUID correctedId = UUID.fromString(body(declare(sender, corrected, "HANDED_OVER")).get("id").asText());
        respond(traveler, correctedId, "DENY").andExpect(status().isOk());
        respond(traveler, correctedId, "CORRECT_TO_RECEIVED").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));

        assertThat(bidRepository.findById(withdrawn.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ACCEPTED);
        assertThat(bidRepository.findById(corrected.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
    }

    /**
     * Recette du 01/12 (R9, M-1) : second démenti de remise après un retrait. Le litige retiré était rouvert (date de
     * résolution effacée) ; un litige {@code HANDOVER_DENIED} neuf s'ouvre, l'ancien reste résolu.
     */
    @Test
    void secondDenial_afterWithdrawal_opensANewHandoverDeniedDispute_theOldOneStaysResolved() throws Exception {
        BidEntity bid = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
        UUID first = UUID.fromString(body(declare(sender, bid, "HANDED_OVER")).get("id").asText());
        respond(traveler, first, "DENY").andExpect(status().isOk());
        respond(sender, first, "WITHDRAW").andExpect(status().isOk());
        List<DisputeEntity> afterWithdrawal = handoverDenied(bid);
        assertThat(afterWithdrawal).singleElement().satisfies(d -> {
            assertThat(d.getStatus()).isEqualTo(DisputeTypes.STATUS_RESOLVED);
            assertThat(d.getResolutionType()).isEqualTo(DisputeTypes.RESOLUTION_WITHDRAWN_BY_PARTY);
        });
        UUID withdrawnId = afterWithdrawal.get(0).getId();

        UUID second = UUID.fromString(body(declare(sender, bid, "HANDED_OVER")).get("id").asText());
        respond(traveler, second, "DENY").andExpect(status().isOk());

        List<DisputeEntity> disputes = handoverDenied(bid);
        assertThat(disputes).hasSize(2);
        assertThat(disputes).filteredOn(d -> d.getId().equals(withdrawnId)).singleElement().satisfies(d -> {
            assertThat(d.getStatus()).isEqualTo(DisputeTypes.STATUS_RESOLVED);
            assertThat(d.getResolutionType()).isEqualTo(DisputeTypes.RESOLUTION_WITHDRAWN_BY_PARTY);
            assertThat(d.getResolvedAt()).isNotNull();
        });
        assertThat(disputes).filteredOn(d -> !d.getId().equals(withdrawnId)).singleElement()
                .satisfies(d -> assertThat(d.getStatus()).isEqualTo(DisputeTypes.STATUS_OPEN));
    }

    private List<DisputeEntity> handoverDenied(BidEntity bid) {
        return disputeRepository.findByBidIdIn(List.of(bid.getId())).stream()
                .filter(d -> DisputeTypes.HANDOVER_DENIED.equals(d.getType())).toList();
    }

    @Test
    void attachPhoto_afterConfirmation_is204_andAForeignKeyIs422() throws Exception {
        BidEntity bid = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
        UUID id = UUID.fromString(body(declare(sender, bid, "HANDED_OVER")).get("id").asText());
        respond(traveler, id, "CONFIRM").andExpect(status().isOk());

        mockMvc.perform(post("/tracking/declarations/{id}/photo", id)
                        .with(authentication(auth(traveler)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"photoKey\":\"tracking/" + UUID.randomUUID() + "/autre.jpg\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mockMvc.perform(post("/tracking/declarations/{id}/photo", id)
                        .with(authentication(auth(traveler)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"photoKey\":\"tracking/" + bid.getId() + "/recu.jpg\"}"))
                .andExpect(status().isNoContent());
        mockMvc.perform(post("/tracking/declarations/{id}/photo", id)
                        .with(authentication(auth(traveler)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"photoKey\":\" \"}"))
                .andExpect(status().is4xxClientError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    // ── Livraison ────────────────────────────────────────────────────────────

    @Test
    void deliveryFlow_travelerDeclares_senderConfirms_completed_deliveryConfirmedEventPublished() throws Exception {
        BidEntity bid = bid(announcement(LocalDate.now().minusDays(3)), BidStatus.IN_TRANSIT);
        String photoKey = "tracking/" + bid.getId() + "/livraison.jpg";

        JsonNode declared = body(mockMvc.perform(post("/tracking/{bid}/declarations", bid.getId())
                        .with(authentication(auth(traveler)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"DELIVERED\",\"photoKey\":\"" + photoKey + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stage").value("DELIVERY"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.autoConfirmAt").isNotEmpty()));
        UUID declarationId = UUID.fromString(declared.get("id").asText());

        // L'expéditeur voit l'écran de validation, avec la photo en URL présignée (jamais la clé) et l'échéance.
        assertThat(userRepository.findById(sender.getId()).orElseThrow().getPendingConfirmationsSeenAt()).isNull();
        pending(sender)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].kind").value("CONFIRM_DELIVERY"))
                .andExpect(jsonPath("$[0].counterpartName").value("Moussa T."))
                .andExpect(jsonPath("$[0].autoConfirmAt").isNotEmpty())
                .andExpect(jsonPath("$[0].declarationPhotoUrl").value(org.hamcrest.Matchers.startsWith("http")))
                .andExpect(jsonPath("$[0].declarationPhotoUrl").value(org.hamcrest.Matchers.not(photoKey)));
        assertThat(userRepository.findById(sender.getId()).orElseThrow().getPendingConfirmationsSeenAt()).isNotNull();
        pending(traveler).andExpect(jsonPath("$.length()").value(0));

        respond(sender, declarationId, "CONFIRM")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.COMPLETED);
        assertThat(events.stream(DeliveryConfirmedEvent.class)).singleElement()
                .extracting(DeliveryConfirmedEvent::getBidId).isEqualTo(bid.getId());
        pending(sender).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void deliveryDenied_travelerSeesScreen8_thenContests_disputeOpened() throws Exception {
        BidEntity bid = bid(announcement(LocalDate.now().minusDays(3)), BidStatus.IN_TRANSIT);
        UUID id = UUID.fromString(body(declare(traveler, bid, "DELIVERED")).get("id").asText());

        respond(sender, id, "DENY").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DENIED"));
        pending(traveler)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].kind").value("DELIVERY_DENIED"))
                .andExpect(jsonPath("$[0].counterpartName").value("Awa D."));

        respond(traveler, id, "CONTEST").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CONTESTED"));
        pending(traveler).andExpect(jsonPath("$.length()").value(0));
        assertThat(events.stream(DisputeOpenedEvent.class).filter(e -> e.getBidId().equals(bid.getId()))
                .map(DisputeOpenedEvent::getType).toList())
                .containsExactly(DisputeTypes.DELIVERY_DENIED_CONTESTED);
    }

    @Test
    void senderSaysReceived_withoutAnyDeclaration_completesTheParcel() throws Exception {
        BidEntity bid = bid(announcement(LocalDate.now().minusDays(3)), BidStatus.IN_TRANSIT);

        declare(sender, bid, "RECEIVED").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CONFIRMED"));

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.COMPLETED);
    }

    // ── Questions posées (écrans 1 et 6) et liste réelle ─────────────────────

    @Test
    void askedQuestions_andNoticeFilters_comeOutOfTheRealQuery() throws Exception {
        BidEntity handoverBid = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
        HandoverDeclarationEntity asked = seedDeclaration(handoverBid, DeclarationStage.HANDOVER,
                DeclarationStatus.ASKED, DeclarationParty.SENDER);
        seedDeclaration(handoverBid, DeclarationStage.HANDOVER, DeclarationStatus.SUPERSEDED, DeclarationParty.SENDER);
        seedDeclaration(handoverBid, DeclarationStage.HANDOVER, DeclarationStatus.WITHDRAWN, DeclarationParty.SENDER);
        HandoverDeclarationEntity acknowledged = seedDeclaration(handoverBid, DeclarationStage.HANDOVER,
                DeclarationStatus.CONTESTED, DeclarationParty.SENDER);
        acknowledged.setNoticeAcknowledgedAt(LocalDateTime.now());
        declarations.save(acknowledged);

        BidEntity deliveryBid = bid(announcement(LocalDate.now().minusDays(3)), BidStatus.IN_TRANSIT);
        HandoverDeclarationEntity deliveryAsked = seedDeclaration(deliveryBid, DeclarationStage.DELIVERY,
                DeclarationStatus.ASKED, DeclarationParty.TRAVELER);

        pending(sender)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].declarationId").value(asked.getId().toString()))
                .andExpect(jsonPath("$[0].kind").value("ASK_SENDER_HANDOVER"))
                .andExpect(jsonPath("$[0].snoozedUntil").doesNotExist());
        pending(traveler)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].declarationId").value(deliveryAsked.getId().toString()))
                .andExpect(jsonPath("$[0].kind").value("ASK_TRAVELER_DELIVERY"));
        pending(stranger).andExpect(jsonPath("$.length()").value(0));

        // « Pas encore » garde la question posée, reportée jusqu'à la prochaine relance.
        respond(sender, asked.getId(), "NOT_YET").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ASKED"));
        JsonNode afterNotYet = body(pending(sender).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].kind").value("ASK_SENDER_HANDOVER")));
        HandoverDeclarationEntity snoozed = declarations.findById(asked.getId()).orElseThrow();
        assertThat(snoozed.getStatus()).isEqualTo(DeclarationStatus.ASKED);
        assertThat(OffsetDateTime.parse(afterNotYet.get(0).get("snoozedUntil").asText()))
                .isEqualTo(snoozed.getNextReminderAt().atOffset(ZoneOffset.UTC))
                .isAfter(OffsetDateTime.now(ZoneOffset.UTC));
        // Le voyageur n'a rien reporté : sa question reste sans report.
        pending(traveler).andExpect(jsonPath("$[0].snoozedUntil").doesNotExist());
    }

    // ── Liste « à confirmer » : ce que chaque écran affiche, chargé par lots ──

    @Test
    void travelerList_ofSeveralParcels_carriesEachScreenFields_inAConstantNumberOfQueries() throws Exception {
        sender.setAvatarUrl("https://cdn.example/awa.jpg");
        userRepository.save(sender);
        // Une remise à confirmer (écran 2) et une livraison à déclarer (écran 6), dont le destinataire s'est retiré.
        BidEntity handover = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
        seedDeclaration(handover, DeclarationStage.HANDOVER, DeclarationStatus.PENDING, DeclarationParty.SENDER);
        LocalDate arrivedOn = LocalDate.now().minusDays(3);
        BidEntity delivery = withRecipient(bid(announcement(arrivedOn), BidStatus.IN_TRANSIT), "Kadi Traoré",
                ReceptionLinkStatus.DECLINED);
        seedDeclaration(delivery, DeclarationStage.DELIVERY, DeclarationStatus.ASKED, DeclarationParty.TRAVELER);
        long withTwo = queriesToList(traveler, 2);

        // Trois fois plus de lignes : deux autres expéditeurs (l'un sans photo de profil), quatre autres trajets.
        UserEntity ibrahim = user("Ibrahim", "Koné", Role.SENDER);
        ibrahim.setAvatarUrl("https://cdn.example/ibrahim.jpg");
        userRepository.save(ibrahim);
        List<BidEntity> denied = new ArrayList<>();
        for (UserEntity other : List.of(ibrahim, user("Fatou", "Sow", Role.SENDER))) {
            BidEntity h = bid(announcement(LocalDate.now().plusDays(12)), BidStatus.ACCEPTED, other);
            seedDeclaration(h, DeclarationStage.HANDOVER, DeclarationStatus.PENDING, DeclarationParty.SENDER);
            BidEntity d = withRecipient(bid(announcement(LocalDate.now().minusDays(2)), BidStatus.ARRIVED, other),
                    "Mariam Diop", ReceptionLinkStatus.CONFIRMED);
            seedDeclaration(d, DeclarationStage.DELIVERY, DeclarationStatus.DENIED, DeclarationParty.TRAVELER);
            denied.add(d);
        }
        long withSix = queriesToList(traveler, 6);

        // Aucune requête par ligne : une lecture par type d'entité pour toute la liste.
        assertThat(withSix).as("requêtes de GET /me/pending-confirmations, 2 lignes → 6 lignes").isEqualTo(withTwo);

        Map<String, JsonNode> byBid = byBidId(body(pending(traveler).andExpect(status().isOk())));
        // Écran 2 : avatar, contenu et poids de l'expéditeur ; rien de la livraison.
        JsonNode screen2 = byBid.get(handover.getId().toString());
        assertThat(screen2.get("kind").asText()).isEqualTo("CONFIRM_HANDOVER");
        assertThat(screen2.get("counterpartAvatarUrl").asText()).isEqualTo("https://cdn.example/awa.jpg");
        assertThat(screen2.get("weightKg").decimalValue()).isEqualByComparingTo("5");
        assertThat(screen2.get("contentCategory").asText()).isEqualTo("Vêtements & tissus");
        assertThat(screenFields(screen2)).containsExactlyInAnyOrder("counterpartAvatarUrl", "weightKg",
                "contentCategory");
        // Écran 6 : arrivée et lieu ; le destinataire retiré n'est plus nommé au voyageur.
        JsonNode screen6 = byBid.get(delivery.getId().toString());
        assertThat(screen6.get("kind").asText()).isEqualTo("ASK_TRAVELER_DELIVERY");
        assertThat(screen6.get("arrivalCity").asText()).isEqualTo("Dakar");
        assertThat(screen6.get("arrivalDate").asText()).isEqualTo(arrivedOn.toString());
        assertThat(screen6.get("deliveryPlace").asText()).isEqualTo("Dakar Plateau");
        assertThat(screenFields(screen6)).containsExactlyInAnyOrder("arrivalCity", "arrivalDate", "deliveryPlace");
        // Écran 8 : le destinataire en « Prénom N. », seul.
        for (BidEntity d : denied) {
            JsonNode screen8 = byBid.get(d.getId().toString());
            assertThat(screen8.get("kind").asText()).isEqualTo("DELIVERY_DENIED");
            assertThat(screen8.get("recipientName").asText()).isEqualTo("Mariam D.");
            assertThat(screenFields(screen8)).containsExactly("recipientName");
        }
        // Expéditeur sans photo de profil : la clé est absente, jamais vide.
        assertThat(byBid.values().stream()
                .filter(n -> n.get("kind").asText().equals("CONFIRM_HANDOVER"))
                .map(n -> n.has("counterpartAvatarUrl")).toList())
                .containsExactlyInAnyOrder(true, true, false);
    }

    @Test
    void senderList_carriesTheDropOffDeadline_andTheRecipientThatTheTravelerNoLongerSees() throws Exception {
        LocalDateTime deadline = LocalDateTime.now(ZoneOffset.UTC).plusDays(1).withNano(0);
        BidEntity handover = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
        handover.setHandoverDeadline(deadline);
        bidRepository.save(handover);
        seedDeclaration(handover, DeclarationStage.HANDOVER, DeclarationStatus.ASKED, DeclarationParty.SENDER);
        BidEntity delivery = withRecipient(bid(announcement(LocalDate.now().minusDays(3)), BidStatus.IN_TRANSIT),
                "Kadi Traoré", ReceptionLinkStatus.DECLINED);
        seedDeclaration(delivery, DeclarationStage.DELIVERY, DeclarationStatus.PENDING, DeclarationParty.TRAVELER);

        Map<String, JsonNode> byBid = byBidId(body(pending(sender).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))));

        // Écran 1 : la date limite de dépôt, seule.
        JsonNode screen1 = byBid.get(handover.getId().toString());
        assertThat(screen1.get("kind").asText()).isEqualTo("ASK_SENDER_HANDOVER");
        assertThat(OffsetDateTime.parse(screen1.get("handoverDeadline").asText()))
                .isEqualTo(deadline.atOffset(ZoneOffset.UTC));
        assertThat(screenFields(screen1)).containsExactly("handoverDeadline");
        // Écran 7 : l'expéditeur a saisi ce destinataire, il le voit toujours (règle de la fiche du colis).
        JsonNode screen7 = byBid.get(delivery.getId().toString());
        assertThat(screen7.get("kind").asText()).isEqualTo("CONFIRM_DELIVERY");
        assertThat(screen7.get("recipientName").asText()).isEqualTo("Kadi T.");
        assertThat(screen7.get("deliveryPlace").asText()).isEqualTo("Dakar Plateau");
        assertThat(screenFields(screen7)).containsExactlyInAnyOrder("recipientName", "deliveryPlace");
        // Jamais de téléphone ni d'e-mail, de personne ni de colis.
        for (JsonNode item : byBid.values()) {
            List<String> keys = new ArrayList<>();
            item.fieldNames().forEachRemaining(keys::add);
            assertThat(keys).noneMatch(k -> k.toLowerCase().contains("phone") || k.toLowerCase().contains("mail"));
        }
    }

    // ── Fiche du colis : déclarations (GET /bids/{id}) ───────────────────────

    @Test
    void bidDetail_listsItsDeclarations_toBothParties_withoutPhotoOrPerson() throws Exception {
        BidEntity handover = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
        bidDetail(sender, handover).andExpect(status().isOk()).andExpect(jsonPath("$.declarations.length()").value(0));

        UUID deniedId = UUID.fromString(body(declare(sender, handover, "HANDED_OVER")).get("id").asText());
        respond(traveler, deniedId, "DENY").andExpect(status().isOk());

        for (UserEntity party : List.of(sender, traveler)) {
            JsonNode detail = body(bidDetail(party, handover)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.declarations.length()").value(1))
                    .andExpect(jsonPath("$.declarations[0].id").value(deniedId.toString()))
                    .andExpect(jsonPath("$.declarations[0].stage").value("HANDOVER"))
                    .andExpect(jsonPath("$.declarations[0].status").value("DENIED"))
                    .andExpect(jsonPath("$.declarations[0].declaredBy").value("SENDER")));
            List<String> keys = new ArrayList<>();
            detail.get("declarations").get(0).fieldNames().forEachRemaining(keys::add);
            assertThat(keys).containsExactlyInAnyOrder("id", "stage", "status", "declaredBy");
        }

        // Livraison déclarée : l'échéance de la validation d'office est servie.
        BidEntity delivery = bid(announcement(LocalDate.now().minusDays(3)), BidStatus.IN_TRANSIT);
        UUID deliveryId = UUID.fromString(body(declare(traveler, delivery, "DELIVERED")).get("id").asText());
        bidDetail(traveler, delivery)
                .andExpect(jsonPath("$.declarations.length()").value(1))
                .andExpect(jsonPath("$.declarations[0].id").value(deliveryId.toString()))
                .andExpect(jsonPath("$.declarations[0].status").value("PENDING"))
                .andExpect(jsonPath("$.declarations[0].declaredBy").value("TRAVELER"))
                .andExpect(jsonPath("$.declarations[0].autoConfirmAt").isNotEmpty());
    }

    @Test
    void bidDetail_ofAnotherUser_is403_andRevealsNoDeclaration() throws Exception {
        BidEntity bid = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
        declare(sender, bid, "HANDED_OVER").andExpect(status().isOk());

        bidDetail(stranger, bid)
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.declarations").doesNotExist());
    }

    @Test
    void parcelCancelledAfterTheQuestion_disappearsFromTheList() throws Exception {
        BidEntity bid = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
        seedDeclaration(bid, DeclarationStage.HANDOVER, DeclarationStatus.ASKED, DeclarationParty.SENDER);
        pending(sender).andExpect(jsonPath("$.length()").value(1));

        bid.setStatus(BidStatus.CANCELLED);
        bidRepository.save(bid);

        pending(sender).andExpect(jsonPath("$.length()").value(0));
    }

    // ── Propriété, validation, authentification ──────────────────────────────

    @Test
    void respond_onOtherUsersDeclaration_returns403ProblemJson() throws Exception {
        BidEntity bid = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
        UUID id = UUID.fromString(body(declare(sender, bid, "HANDED_OVER")).get("id").asText());

        for (String action : new String[]{"CONFIRM", "DENY", "ACKNOWLEDGE", "WITHDRAW", "NOT_YET"}) {
            respond(stranger, id, action)
                    .andExpect(status().isForbidden())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("forbidden"));
        }
        // Une partie ne répond pas à la place de l'autre : le voyageur n'acquitte pas l'avis de l'expéditeur.
        respond(traveler, id, "ACKNOWLEDGE").andExpect(status().isForbidden());
        // Et l'expéditeur ne confirme pas sa propre remise.
        respond(sender, id, "CONFIRM").andExpect(status().isForbidden());
        assertThat(declarations.findById(id).orElseThrow().getStatus()).isEqualTo(DeclarationStatus.PENDING);

        declare(stranger, bid, "HANDED_OVER").andExpect(status().isForbidden());
        pending(stranger).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void invalidRequests_areProblemJson() throws Exception {
        BidEntity bid = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
        UUID id = UUID.fromString(body(declare(sender, bid, "HANDED_OVER")).get("id").asText());

        declare(sender, bid, "FLY").andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("invalid-declaration-action"));
        respond(traveler, id, "FLY").andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-declaration-action"));
        // Action d'une autre étape : 409.
        respond(traveler, id, "CONTEST").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("declaration-not-open"));
        respond(traveler, UUID.randomUUID(), "CONFIRM").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("declaration-not-found"));
        mockMvc.perform(post("/tracking/{bid}/declarations", bid.getId())
                        .with(authentication(auth(sender)))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().is4xxClientError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mockMvc.perform(post("/tracking/declarations/{id}/respond", id)
                        .with(authentication(auth(traveler)))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"photoKey\":\"x\"}"))
                .andExpect(status().is4xxClientError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void withoutAuthentication_everyEndpointIsRefused() throws Exception {
        UUID id = UUID.randomUUID();
        String body = "{\"action\":\"CONFIRM\"}";
        mockMvc.perform(get("/me/pending-confirmations")).andExpect(status().is4xxClientError());
        mockMvc.perform(post("/tracking/{id}/declarations", id).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(post("/tracking/declarations/{id}/respond", id).contentType(MediaType.APPLICATION_JSON)
                .content(body)).andExpect(status().is4xxClientError());
        mockMvc.perform(post("/tracking/announcements/{id}/declarations/confirm-all", id)
                .contentType(MediaType.APPLICATION_JSON).content("{\"declarationIds\":[\"" + id + "\"]}"))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(post("/tracking/declarations/{id}/photo", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"photoKey\":\"k\"}")).andExpect(status().is4xxClientError());
    }

    // ── Interrupteur éteint ──────────────────────────────────────────────────

    /** Contexte à part : l'interrupteur est une propriété liée au démarrage. */
    @Nested
    @TestPropertySource(properties = "yadony.handover-declarations.enabled=false")
    class FlagOff {

        @Autowired MockMvc offMvc;

        @Test
        void flagOff_endpointsReturn404() throws Exception {
            UUID id = UUID.randomUUID();
            for (MockHttpServletRequestBuilder request : List.of(
                    get("/me/pending-confirmations"),
                    post("/tracking/{id}/declarations", id).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"action\":\"HANDED_OVER\"}"),
                    post("/tracking/declarations/{id}/respond", id).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"action\":\"CONFIRM\"}"),
                    post("/tracking/announcements/{id}/declarations/confirm-all", id)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"declarationIds\":[\"" + id + "\"]}"),
                    post("/tracking/declarations/{id}/photo", id).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"photoKey\":\"k\"}"))) {
                offMvc.perform(request.with(authentication(auth(sender))))
                        .andExpect(status().isNotFound())
                        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                        .andExpect(jsonPath("$.code").value("feature-disabled"));
            }
        }

        @Test
        void flagOff_bidDetailStillAnswers_withAnEmptyDeclarationList() throws Exception {
            BidEntity bid = bid(announcement(LocalDate.now().plusDays(10)), BidStatus.ACCEPTED);
            seedDeclaration(bid, DeclarationStage.HANDOVER, DeclarationStatus.PENDING, DeclarationParty.SENDER);

            offMvc.perform(get("/bids/{bidId}", bid.getId()).with(authentication(auth(sender))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(bid.getId().toString()))
                    .andExpect(jsonPath("$.declarations.length()").value(0));
        }
    }

    // ── Aides ────────────────────────────────────────────────────────────────

    private ResultActions pending(UserEntity who) throws Exception {
        return mockMvc.perform(get("/me/pending-confirmations").with(authentication(auth(who))));
    }

    private ResultActions bidDetail(UserEntity who, BidEntity bid) throws Exception {
        return mockMvc.perform(get("/bids/{bidId}", bid.getId()).with(authentication(auth(who))));
    }

    private ResultActions declare(UserEntity who, BidEntity bid, String action) throws Exception {
        return mockMvc.perform(post("/tracking/{bidId}/declarations", bid.getId())
                .with(authentication(auth(who)))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\":\"" + action + "\"}"));
    }

    private ResultActions respond(UserEntity who, UUID declarationId, String action) throws Exception {
        return mockMvc.perform(post("/tracking/declarations/{id}/respond", declarationId)
                .with(authentication(auth(who)))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\":\"" + action + "\"}"));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private static UsernamePasswordAuthenticationToken auth(UserEntity user) {
        return new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null, user.getRoles().stream()
                .map(r -> new SimpleGrantedAuthority("ROLE_" + r.name())).toList());
    }

    private UserEntity user(String first, String last, Role role) {
        UserEntity u = new UserEntity();
        UUID unique = UUID.randomUUID();
        u.setFirebaseUid("uid-decl-" + unique);
        u.setUsername("u" + unique.toString().replace("-", "").substring(0, 15));
        u.setFirstName(first);
        u.setLastName(last);
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.VERIFIED);
        u.setRoles(new HashSet<>(Set.of(role)));
        u.setTotalTrips(0);
        return userRepository.save(u);
    }

    private AnnouncementEntity announcement(LocalDate departure) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(traveler.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(departure);
        a.setDepartureTime(LocalTime.of(10, 0));
        a.setTimezone("Europe/Paris");
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Paris CDG");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Dakar Plateau");
        a.setDeliveryLat(new BigDecimal("14.690000"));
        a.setDeliveryLng(new BigDecimal("-17.440000"));
        a.setAvailableKg(new BigDecimal("10.00"));
        a.setTotalKg(new BigDecimal("10.00"));
        a.setPricePerKg(new BigDecimal("8.00"));
        a.setStatus(AnnouncementStatus.ACTIVE);
        return announcementRepository.save(a);
    }

    /** Champs d'écran de {@code PendingConfirmationDto} : ceux qu'un seul écran affiche. */
    private static final Set<String> SCREEN_FIELDS = Set.of("handoverDeadline", "arrivalCity", "arrivalDate",
            "recipientName", "deliveryPlace", "weightKg", "contentCategory", "counterpartAvatarUrl");

    private static List<String> screenFields(JsonNode item) {
        List<String> keys = new ArrayList<>();
        item.fieldNames().forEachRemaining(k -> {
            if (SCREEN_FIELDS.contains(k)) {
                keys.add(k);
            }
        });
        return keys;
    }

    private static Map<String, JsonNode> byBidId(JsonNode list) {
        Map<String, JsonNode> byBid = new HashMap<>();
        list.forEach(item -> byBid.put(item.get("bidId").asText(), item));
        return byBid;
    }

    /**
     * Requêtes SQL d'un {@code GET /me/pending-confirmations}, après un appel à blanc. Les statistiques Hibernate
     * comptent aussi les tâches planifiées du contexte : le minimum de trois lectures écarte leur bruit.
     */
    private long queriesToList(UserEntity who, int expectedItems) throws Exception {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean enabled = statistics.isStatisticsEnabled();
        statistics.setStatisticsEnabled(true);
        try {
            pending(who).andExpect(status().isOk());
            long fewest = Long.MAX_VALUE;
            for (int i = 0; i < 3; i++) {
                statistics.clear();
                pending(who).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(expectedItems));
                fewest = Math.min(fewest, statistics.getPrepareStatementCount());
            }
            return fewest;
        } finally {
            statistics.setStatisticsEnabled(enabled);
        }
    }

    /** Destinataire saisi, rattaché à un compte qui a répondu {@code status}. */
    private BidEntity withRecipient(BidEntity bid, String name, ReceptionLinkStatus status) {
        bid.setRecipientName(name);
        bidRepository.save(bid);
        UserEntity account = user(name.split(" ")[0], name.split(" ")[1], Role.SENDER);
        BidRecipientLinkEntity link = new BidRecipientLinkEntity(bid.getId(), account.getId());
        link.respond(status, OffsetDateTime.now(ZoneOffset.UTC));
        recipientLinks.save(link);
        return bid;
    }

    private BidEntity bid(AnnouncementEntity announcement, BidStatus status) {
        return bid(announcement, status, sender);
    }

    private BidEntity bid(AnnouncementEntity announcement, BidStatus status, UserEntity owner) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(announcement.getId());
        bid.setSenderId(owner.getId());
        bid.setWeightKg(new BigDecimal("5.00"));
        bid.setContentCategory("Vêtements & tissus");
        bid.setStatus(status);
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        bid.setConfirmationCode("123456");
        bid.setConfirmationCodeAttempts(0);
        return bidRepository.save(bid);
    }

    private HandoverDeclarationEntity seedDeclaration(BidEntity bid, DeclarationStage stage,
                                                      DeclarationStatus status, DeclarationParty party) {
        HandoverDeclarationEntity d = new HandoverDeclarationEntity();
        d.setBidId(bid.getId());
        d.setAnnouncementId(bid.getAnnouncementId());
        d.setStage(stage);
        d.setStatus(status);
        d.setDeclaredBy(party);
        d.setReminderCount(0);
        return declarations.save(d);
    }
}
