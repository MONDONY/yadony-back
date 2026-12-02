package com.yadony.api.admin;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.account.AdminRole;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.cancellation.AdminBidCancelReason;
import com.yadony.api.cancellation.AdminBidCancellationService;
import com.yadony.api.cancellation.dto.AdminBidCancelRequest;
import com.yadony.api.disputes.DisputeEntity;
import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.tracking.declaration.DeclarationParty;
import com.yadony.api.tracking.declaration.DeclarationStage;
import com.yadony.api.tracking.declaration.DeclarationStatus;
import com.yadony.api.tracking.declaration.HandoverDeclarationEntity;
import com.yadony.api.tracking.declaration.HandoverDeclarationRepository;
import com.yadony.api.tracking.declaration.HandoverDeclarationService;
import com.yadony.api.tracking.declaration.events.DeclarationDisputeWithdrawnEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Décision admin sur le statut du colis d'un litige de déclaration, services et base réels (PostgreSQL embarqué :
 * la remise prend des verrous {@code FOR NO KEY UPDATE} que H2 ne comprend pas).
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = "yadony.handover-declarations.enabled=true")
class AdminParcelDecisionIT {

    private static final UUID ADMIN_ID = UUID.randomUUID();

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
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired DisputeRepository disputeRepository;
    @Autowired HandoverDeclarationRepository declarations;
    @Autowired HandoverDeclarationService declarationService;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationEvents events;
    @MockitoSpyBean AdminBidCancellationService cancellationService;

    private UserEntity sender;
    private UserEntity traveler;

    @BeforeEach
    void seedUsers() {
        sender = user(Role.SENDER);
        traveler = user(Role.TRAVELER);
    }

    @Test
    void handedOver_onHandoverUnconfirmed_bidHandedOver_codeGenerated_disputeResolved() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ACCEPTED);
        HandoverDeclarationEntity declaration = declaration(bid, DeclarationStage.HANDOVER, DeclarationStatus.CONTESTED,
                DisputeTypes.HANDOVER_UNCONFIRMED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.HANDOVER_UNCONFIRMED);

        decide(dispute, "HANDED_OVER")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.resolution").value("PARCEL_HANDED_OVER"));

        BidEntity after = bidRepository.findById(bid.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        assertThat(after.getConfirmationCode()).isNotNull();
        assertThat(declarations.findById(declaration.getId()).orElseThrow().getStatus())
                .isEqualTo(DeclarationStatus.CONFIRMED);
        DisputeEntity resolved = disputeRepository.findById(dispute.getId()).orElseThrow();
        assertThat(resolved.getStatus()).isEqualTo(DisputeTypes.STATUS_RESOLVED);
        assertThat(resolved.getResolutionType()).isEqualTo("PARCEL_HANDED_OVER");
        assertThat(resolved.getResolvedAt()).isNotNull();
        assertThat(events.stream(DisputeResolvedEvent.class).filter(e -> e.disputeId().equals(dispute.getId())))
                .hasSize(1);
        // Le litige est tranché par l'admin : la déclaration close ne le « retire » pas.
        assertThat(events.stream(DeclarationDisputeWithdrawnEvent.class)
                .filter(e -> e.bidId().equals(bid.getId()))).isEmpty();
        assertThat(auditCount(dispute.getId(), "DISPUTE_PARCEL_DECISION")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'DEPART'"
                + " AND scan_method = 'DECLARATION'", Integer.class, bid.getId())).isEqualTo(1);
    }

    @Test
    void delivered_onDeliveryDeniedContested_completed_deliveryConfirmedEvent() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ARRIVED);
        HandoverDeclarationEntity declaration = declaration(bid, DeclarationStage.DELIVERY, DeclarationStatus.CONTESTED,
                DisputeTypes.DELIVERY_DENIED_CONTESTED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.DELIVERY_DENIED_CONTESTED);

        decide(dispute, "DELIVERED")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resolution").value("PARCEL_DELIVERED"));

        BidEntity after = bidRepository.findById(bid.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(BidStatus.COMPLETED);
        assertThat(after.getConfirmationCode()).isNull();
        assertThat(events.stream(DeliveryConfirmedEvent.class).filter(e -> e.getBidId().equals(bid.getId())))
                .hasSize(1);
        assertThat(declarations.findById(declaration.getId()).orElseThrow().getStatus())
                .isEqualTo(DeclarationStatus.CONFIRMED);
        DisputeEntity resolved = disputeRepository.findById(dispute.getId()).orElseThrow();
        assertThat(resolved.getStatus()).isEqualTo(DisputeTypes.STATUS_RESOLVED);
        assertThat(resolved.getResolutionType()).isEqualTo("PARCEL_DELIVERED");
        assertThat(events.stream(DeclarationDisputeWithdrawnEvent.class)
                .filter(e -> e.bidId().equals(bid.getId()))).isEmpty();
        assertThat(auditCount(dispute.getId(), "DISPUTE_PARCEL_DECISION")).isEqualTo(1);
    }

    @Test
    void notHandedOver_cancelsAndRefunds_viaAdminBidCancellation() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ACCEPTED);
        HandoverDeclarationEntity declaration = declaration(bid, DeclarationStage.HANDOVER, DeclarationStatus.DENIED,
                DisputeTypes.HANDOVER_DENIED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.HANDOVER_DENIED);

        decide(dispute, "NOT_HANDED_OVER")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resolution").value("PARCEL_NOT_HANDED_OVER"));

        ArgumentCaptor<AdminBidCancelRequest> request = ArgumentCaptor.forClass(AdminBidCancelRequest.class);
        verify(cancellationService).cancel(eq(bid.getId()), eq(ADMIN_ID), request.capture());
        assertThat(request.getValue().reason()).isEqualTo(AdminBidCancelReason.OTHER);
        assertThat(request.getValue().note()).contains(dispute.getId().toString()).contains("Note de l'admin");
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.CANCELLED);
        // Le remboursement intégral part de l'événement d'annulation habituel (payments.RefundProcessor).
        assertThat(events.stream(BidRejectedEvent.class).filter(e -> e.getBidId().equals(bid.getId())))
                .singleElement()
                .satisfies(e -> assertThat(e.getReason()).isEqualTo(BidRejectedEvent.REASON_CANCELLED_BY_ADMIN));
        assertThat(declarations.findById(declaration.getId()).orElseThrow().getStatus())
                .isEqualTo(DeclarationStatus.SUPERSEDED);
        DisputeEntity resolved = disputeRepository.findById(dispute.getId()).orElseThrow();
        assertThat(resolved.getStatus()).isEqualTo(DisputeTypes.STATUS_RESOLVED);
        assertThat(resolved.getResolutionType()).isEqualTo("PARCEL_NOT_HANDED_OVER");
        assertThat(events.stream(DeclarationDisputeWithdrawnEvent.class)
                .filter(e -> e.bidId().equals(bid.getId()))).isEmpty();
    }

    /**
     * Revue finale, Mineur 3 : un litige de livraison tranché par {@code /resolve} (sans décision sur le colis) clôt
     * la déclaration CONTESTED qui l'avait ouvert, sans « retirer » le litige : sinon {@code declareDelivered}
     * renvoyait {@code delivery-dispute-open} à vie.
     */
    @Test
    void resolve_onDeliveryDeniedContested_closesTheContestedDeclaration() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ARRIVED);
        HandoverDeclarationEntity declaration = declaration(bid, DeclarationStage.DELIVERY, DeclarationStatus.CONTESTED,
                DisputeTypes.DELIVERY_DENIED_CONTESTED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.DELIVERY_DENIED_CONTESTED);

        mockMvc.perform(post("/admin/disputes/{id}/resolve", dispute.getId())
                        .with(authentication(admin("ROLE_ADMIN", "DISPUTE_RESOLVE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\":\"DISMISSED\",\"note\":\"tranché\"}"))
                .andExpect(status().isOk());

        assertThat(declarations.findById(declaration.getId()).orElseThrow().getStatus())
                .isEqualTo(DeclarationStatus.SUPERSEDED);
        assertThat(auditCount(declaration.getId(), "DECLARATION_CLOSED_BY_DISPUTE_RESOLUTION")).isEqualTo(1);
        assertThat(events.stream(DeclarationDisputeWithdrawnEvent.class)
                .filter(e -> e.bidId().equals(bid.getId()))).isEmpty();
        DisputeEntity resolved = disputeRepository.findById(dispute.getId()).orElseThrow();
        assertThat(resolved.getResolutionType()).isEqualTo("DISMISSED");
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ARRIVED);
    }

    /**
     * Recette du 01/12 (M-1) : après « Classer sans suite » ou « Trancher pour l'expéditeur » sur un litige de
     * livraison, le voyageur redéclarait « J'ai livré » (200) et était versé d'office au bout de 48 h de silence. La
     * redéclaration est refusée en 409 {@code delivery-dispute-decided}, en français et en anglais.
     */
    @Test
    void resolveDeliveryDispute_thenTravelerRedeclares_is409DeliveryDisputeDecided() throws Exception {
        for (String resolution : List.of("DISMISSED", "RESOLVED_FOR_SENDER")) {
            BidEntity bid = bid(departedTrip(), BidStatus.ARRIVED);
            HandoverDeclarationEntity declaration = declaration(bid, DeclarationStage.DELIVERY,
                    DeclarationStatus.CONTESTED, DisputeTypes.DELIVERY_DENIED_CONTESTED);
            DisputeEntity dispute = dispute(bid, DisputeTypes.DELIVERY_DENIED_CONTESTED);

            mockMvc.perform(post("/admin/disputes/{id}/resolve", dispute.getId())
                            .with(authentication(admin("ROLE_ADMIN", "DISPUTE_RESOLVE")))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"resolution\":\"" + resolution + "\",\"note\":\"tranché\"}"))
                    .andExpect(status().isOk());
            assertThat(declarations.findById(declaration.getId()).orElseThrow().getStatus())
                    .as(resolution).isEqualTo(DeclarationStatus.SUPERSEDED);

            declareDelivered(bid, "fr")
                    .andExpect(status().isConflict())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("delivery-dispute-decided"))
                    .andExpect(jsonPath("$.title").value("Litige de livraison déjà tranché"));
            declareDelivered(bid, "en")
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("delivery-dispute-decided"))
                    .andExpect(jsonPath("$.title").value("Delivery dispute already decided"));

            assertThat(declarations.findOpenByBidIdAndStage(bid.getId(), DeclarationStage.DELIVERY))
                    .as(resolution).isEmpty();
            assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ARRIVED);
        }
    }

    /**
     * Recette du 01/12 (M-1), défense en profondeur et V408 : une déclaration de livraison restée en attente alors que
     * l'admin a déjà classé un litige {@code DELIVERY_UNCONFIRMED} (donnée d'avant le correctif) arrive à échéance,
     * l'app de l'expéditeur ayant lu sa liste. Aucun versement : un litige {@code DELIVERY_UNCONFIRMED} NEUF s'ouvre
     * pour l'admin, l'ancien garde sa décision.
     */
    @Test
    void legacyPendingDelivery_afterAdminDecision_isNeverAutoConfirmed_andOpensANewDisputeOfTheSameType() {
        BidEntity bid = bid(departedTrip(), BidStatus.ARRIVED);
        DisputeEntity dismissed = dispute(bid, DisputeTypes.DELIVERY_UNCONFIRMED);
        dismissed.setStatus(DisputeTypes.STATUS_RESOLVED);
        dismissed.setResolutionType("DISMISSED");
        dismissed.setResolutionNote("classé");
        disputeRepository.save(dismissed);
        sender.setPendingConfirmationsSeenAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(3));
        userRepository.save(sender);
        HandoverDeclarationEntity pending = declaration(bid, DeclarationStage.DELIVERY, DeclarationStatus.PENDING, null);
        pending.setDeclarerId(traveler.getId());
        pending.setDeclaredAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(49));
        pending.setAutoConfirmAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
        declarations.save(pending);

        declarationService.autoConfirmOrEscalate(pending.getId(), java.time.Instant.now());

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ARRIVED);
        assertThat(events.stream(DeliveryConfirmedEvent.class).filter(e -> e.getBidId().equals(bid.getId())))
                .isEmpty();
        HandoverDeclarationEntity after = declarations.findById(pending.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(DeclarationStatus.CONTESTED);
        assertThat(after.getDisputeType()).isEqualTo(DisputeTypes.DELIVERY_UNCONFIRMED);
        List<DisputeEntity> sameType = disputeRepository.findByBidIdIn(List.of(bid.getId())).stream()
                .filter(d -> DisputeTypes.DELIVERY_UNCONFIRMED.equals(d.getType())).toList();
        assertThat(sameType).hasSize(2);
        assertThat(sameType).filteredOn(d -> d.getId().equals(dismissed.getId())).singleElement()
                .satisfies(d -> {
                    assertThat(d.getStatus()).isEqualTo(DisputeTypes.STATUS_RESOLVED);
                    assertThat(d.getResolutionType()).isEqualTo("DISMISSED");
                    assertThat(d.getResolutionNote()).isEqualTo("classé");
                });
        assertThat(sameType).filteredOn(d -> !d.getId().equals(dismissed.getId())).singleElement()
                .satisfies(d -> {
                    assertThat(d.getStatus()).isEqualTo(DisputeTypes.STATUS_OPEN);
                    assertThat(d.isRefundFrozen()).isTrue();
                });
    }

    /**
     * V408 sur PostgreSQL : les quatre types renouvelables acceptent un nouveau litige une fois le précédent résolu,
     * jamais deux litiges ouverts du même type ; les autres types gardent l'unicité stricte par colis et par type.
     */
    @Test
    void v408_renewableTypes_oneOpenAtATime_otherTypesStayUnique() {
        BidEntity bid = bid(departedTrip(), BidStatus.ACCEPTED);
        DisputeEntity first = dispute(bid, DisputeTypes.HANDOVER_DENIED);
        assertThatThrownBy(() -> disputeRepository.saveAndFlush(newDispute(bid, DisputeTypes.HANDOVER_DENIED)))
                .isInstanceOf(DataIntegrityViolationException.class);

        first.setStatus(DisputeTypes.STATUS_RESOLVED);
        first.setResolutionType(DisputeTypes.RESOLUTION_WITHDRAWN_BY_PARTY);
        disputeRepository.saveAndFlush(first);
        assertThatCode(() -> disputeRepository.saveAndFlush(newDispute(bid, DisputeTypes.HANDOVER_DENIED)))
                .doesNotThrowAnyException();

        DisputeEntity absence = dispute(bid, DisputeTypes.SENDER_NO_SHOW_UNCONTESTED);
        absence.setStatus(DisputeTypes.STATUS_RESOLVED);
        disputeRepository.saveAndFlush(absence);
        assertThatThrownBy(() -> disputeRepository.saveAndFlush(
                newDispute(bid, DisputeTypes.SENDER_NO_SHOW_UNCONTESTED)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private ResultActions declareDelivered(BidEntity bid, String language) throws Exception {
        return mockMvc.perform(post("/tracking/{bidId}/declarations", bid.getId())
                .with(authentication(new UsernamePasswordAuthenticationToken(traveler.getFirebaseUid(), null,
                        List.of(new SimpleGrantedAuthority("ROLE_TRAVELER")))))
                .header("Accept-Language", language)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\":\"DELIVERED\"}"));
    }

    private DisputeEntity newDispute(BidEntity bid, String type) {
        DisputeEntity d = new DisputeEntity();
        d.setBidId(bid.getId());
        d.setSenderId(sender.getId());
        d.setTravelerId(traveler.getId());
        d.setType(type);
        d.setStatus(DisputeTypes.STATUS_OPEN);
        return d;
    }

    @Test
    void decisionOnSenderNoShowContested_isNotAllowed() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ACCEPTED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.SENDER_NO_SHOW_CONTESTED);

        decide(dispute, "HANDED_OVER")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("parcel-decision-not-allowed"));

        assertUntouched(bid, dispute, BidStatus.ACCEPTED);
    }

    @Test
    void decisionWithoutAuthority_returns403() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ACCEPTED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.HANDOVER_UNCONFIRMED);

        mockMvc.perform(post("/admin/disputes/{id}/parcel-decision", dispute.getId())
                        .with(authentication(admin("ROLE_ADMIN", "DISPUTE_VIEW")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"HANDED_OVER\"}"))
                .andExpect(status().isForbidden());

        assertUntouched(bid, dispute, BidStatus.ACCEPTED);
    }

    @Test
    void deliveredOnAcceptedBid_isIncompatible() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ACCEPTED);
        HandoverDeclarationEntity declaration = declaration(bid, DeclarationStage.HANDOVER, DeclarationStatus.CONTESTED,
                DisputeTypes.HANDOVER_UNCONFIRMED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.HANDOVER_UNCONFIRMED);

        decide(dispute, "DELIVERED")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("parcel-decision-incompatible"));

        // Toute la décision est annulée : litige ouvert, colis et déclaration inchangés, rien publié.
        assertUntouched(bid, dispute, BidStatus.ACCEPTED);
        assertThat(declarations.findById(declaration.getId()).orElseThrow().getStatus())
                .isEqualTo(DeclarationStatus.CONTESTED);
        assertThat(events.stream(DisputeResolvedEvent.class)).isEmpty();
        assertThat(events.stream(DeliveryConfirmedEvent.class)).isEmpty();
    }

    @Test
    void decisionOnResolvedDispute_returns409() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ACCEPTED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.HANDOVER_UNCONFIRMED);
        dispute.setStatus(DisputeTypes.STATUS_RESOLVED);
        disputeRepository.save(dispute);

        decide(dispute, "HANDED_OVER")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("dispute-not-open"));

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ACCEPTED);
    }

    @Test
    void invalidDecision_returns422_problemJson() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ACCEPTED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.HANDOVER_UNCONFIRMED);

        for (String body : List.of("{}", "{\"decision\":\"LOST\"}")) {
            mockMvc.perform(post("/admin/disputes/{id}/parcel-decision", dispute.getId())
                            .with(authentication(admin("ROLE_ADMIN", "DISPUTE_RESOLVE")))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        }
        assertUntouched(bid, dispute, BidStatus.ACCEPTED);
    }

    @Test
    void resolveRacingParcelDecision_disputeResolvedOnce_atMostOnePayout() throws Exception {
        for (int round = 0; round < 5; round++) {
            BidEntity bid = bid(departedTrip(), BidStatus.ARRIVED);
            declaration(bid, DeclarationStage.DELIVERY, DeclarationStatus.CONTESTED,
                    DisputeTypes.DELIVERY_DENIED_CONTESTED);
            DisputeEntity dispute = dispute(bid, DisputeTypes.DELIVERY_DENIED_CONTESTED);

            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                java.util.concurrent.Future<Integer> parcel = pool.submit(() -> {
                    start.await();
                    return decide(dispute, "DELIVERED").andReturn().getResponse().getStatus();
                });
                java.util.concurrent.Future<Integer> resolve = pool.submit(() -> {
                    start.await();
                    return mockMvc.perform(post("/admin/disputes/{id}/resolve", dispute.getId())
                                    .with(authentication(admin("ROLE_ADMIN", "DISPUTE_RESOLVE")))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"resolution\":\"DISMISSED\",\"note\":\"course\"}"))
                            .andReturn().getResponse().getStatus();
                });
                start.countDown();
                List<Integer> statuses = List.of(parcel.get(60, java.util.concurrent.TimeUnit.SECONDS),
                        resolve.get(60, java.util.concurrent.TimeUnit.SECONDS));

                // Exactement une décision passe, l'autre relit le litige sous verrou et reçoit 409.
                assertThat(statuses).containsExactlyInAnyOrder(200, 409);
            } finally {
                pool.shutdownNow();
            }
            int decisions = auditCount(dispute.getId(), "DISPUTE_PARCEL_DECISION")
                    + auditCount(dispute.getId(), "RESOLVE");
            assertThat(decisions).isEqualTo(1);
            // Au plus un versement : une seule livraison décidée (un DeliveryConfirmedEvent par audit d'arrivée).
            Integer deliveries = jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = ? "
                    + "AND payload->>'bidId' = ?", Integer.class, "DELIVERY_CONFIRMED_BY_ADMIN", bid.getId().toString());
            assertThat(deliveries).isLessThanOrEqualTo(1);
            DisputeEntity after = disputeRepository.findById(dispute.getId()).orElseThrow();
            assertThat(after.getStatus()).isEqualTo(DisputeTypes.STATUS_RESOLVED);
            assertThat(after.getResolutionType()).isIn("PARCEL_DELIVERED", "DISMISSED");
            assertThat(deliveries).isEqualTo("PARCEL_DELIVERED".equals(after.getResolutionType()) ? 1 : 0);
        }
    }

    @Test
    void handedOver_requiresPaymentRelease() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ACCEPTED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.HANDOVER_UNCONFIRMED);

        assertPermissionRequired(decideAs(dispute, "HANDED_OVER",
                "ROLE_ADMIN", "DISPUTE_RESOLVE", "PAYMENT_REFUND", "ADMIN_MANAGE"));
        assertUntouched(bid, dispute, BidStatus.ACCEPTED);

        decideAs(dispute, "HANDED_OVER", "ROLE_ADMIN", "DISPUTE_RESOLVE", "PAYMENT_RELEASE")
                .andExpect(status().isOk());
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
    }

    @Test
    void delivered_requiresPaymentRelease() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ARRIVED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.DELIVERY_UNCONFIRMED);

        assertPermissionRequired(decideAs(dispute, "DELIVERED",
                "ROLE_ADMIN", "DISPUTE_RESOLVE", "PAYMENT_REFUND", "ADMIN_MANAGE"));
        assertUntouched(bid, dispute, BidStatus.ARRIVED);
        assertThat(events.stream(DeliveryConfirmedEvent.class)).isEmpty();

        decideAs(dispute, "DELIVERED", "ROLE_ADMIN", "DISPUTE_RESOLVE", "PAYMENT_RELEASE")
                .andExpect(status().isOk());
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.COMPLETED);
    }

    @Test
    void notHandedOver_requiresAdminManageAndPaymentRefund() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ACCEPTED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.HANDOVER_DENIED);

        assertPermissionRequired(decideAs(dispute, "NOT_HANDED_OVER",
                "ROLE_ADMIN", "DISPUTE_RESOLVE", "PAYMENT_RELEASE", "PAYMENT_REFUND"));
        assertPermissionRequired(decideAs(dispute, "NOT_HANDED_OVER",
                "ROLE_ADMIN", "DISPUTE_RESOLVE", "PAYMENT_RELEASE", "ADMIN_MANAGE"));
        assertUntouched(bid, dispute, BidStatus.ACCEPTED);

        decideAs(dispute, "NOT_HANDED_OVER", "ROLE_ADMIN", "DISPUTE_RESOLVE", "ADMIN_MANAGE", "PAYMENT_REFUND")
                .andExpect(status().isOk());
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.CANCELLED);
    }

    private static void assertPermissionRequired(ResultActions result) throws Exception {
        result.andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("parcel-decision-permission-required"));
    }

    // ── Aides ────────────────────────────────────────────────────────────────

    private ResultActions decide(DisputeEntity dispute, String decision) throws Exception {
        return decideAs(dispute, decision, "ROLE_ADMIN", "DISPUTE_VIEW", "DISPUTE_RESOLVE", "PAYMENT_RELEASE",
                "PAYMENT_REFUND", "ADMIN_MANAGE");
    }

    private ResultActions decideAs(DisputeEntity dispute, String decision, String... authorities) throws Exception {
        return mockMvc.perform(post("/admin/disputes/{id}/parcel-decision", dispute.getId())
                .with(authentication(admin(authorities)))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"" + decision + "\",\"note\":\"Note de l'admin\"}"));
    }

    private void assertUntouched(BidEntity bid, DisputeEntity dispute, BidStatus expected) {
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(expected);
        DisputeEntity d = disputeRepository.findById(dispute.getId()).orElseThrow();
        assertThat(d.getStatus()).isEqualTo(DisputeTypes.STATUS_OPEN);
        assertThat(d.getResolutionType()).isNull();
    }

    private int auditCount(UUID entityId, String action) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE entity_id = ? AND action = ?",
                Integer.class, entityId, action);
    }

    private static UsernamePasswordAuthenticationToken admin(String... authorities) {
        return new UsernamePasswordAuthenticationToken(
                new AdminPrincipal(ADMIN_ID, "admin@yadony.test", AdminRole.ADMIN, false, "uid-admin"),
                null, java.util.Arrays.stream(authorities).map(SimpleGrantedAuthority::new).toList());
    }

    private UserEntity user(Role role) {
        UserEntity u = new UserEntity();
        UUID unique = UUID.randomUUID();
        u.setFirebaseUid("uid-parcel-" + unique);
        u.setUsername("u" + unique.toString().replace("-", "").substring(0, 15));
        u.setFirstName("Prenom");
        u.setLastName("Nom");
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.VERIFIED);
        u.setRoles(new HashSet<>(Set.of(role)));
        u.setTotalTrips(0);
        return userRepository.save(u);
    }

    private AnnouncementEntity departedTrip() {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(traveler.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().minusDays(2));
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

    private BidEntity bid(AnnouncementEntity announcement, BidStatus status) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(announcement.getId());
        bid.setSenderId(sender.getId());
        bid.setWeightKg(new BigDecimal("5.00"));
        bid.setContentCategory("Vêtements & tissus");
        bid.setStatus(status);
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        if (status != BidStatus.ACCEPTED) {
            bid.setConfirmationCode("123456");
            bid.setConfirmationCodeAttempts(0);
        }
        return bidRepository.save(bid);
    }

    private HandoverDeclarationEntity declaration(BidEntity bid, DeclarationStage stage, DeclarationStatus status,
                                                  String disputeType) {
        HandoverDeclarationEntity d = new HandoverDeclarationEntity();
        d.setBidId(bid.getId());
        d.setAnnouncementId(bid.getAnnouncementId());
        d.setStage(stage);
        d.setStatus(status);
        d.setDeclaredBy(stage == DeclarationStage.HANDOVER ? DeclarationParty.SENDER : DeclarationParty.TRAVELER);
        d.setReminderCount(0);
        d.setDisputeType(disputeType);
        return declarations.save(d);
    }

    private DisputeEntity dispute(BidEntity bid, String type) {
        DisputeEntity d = new DisputeEntity();
        d.setBidId(bid.getId());
        d.setSenderId(sender.getId());
        d.setTravelerId(traveler.getId());
        d.setType(type);
        d.setStatus(DisputeTypes.STATUS_OPEN);
        return disputeRepository.save(d);
    }

    // ── Fiche litige : aide à la décision ────────────────────────────────────

    private ResultActions detail(DisputeEntity dispute) throws Exception {
        return mockMvc.perform(get("/admin/disputes/{id}", dispute.getId())
                .with(authentication(admin("ROLE_ADMIN", "DISPUTE_VIEW"))));
    }

    @Test
    void detail_acceptedBid_exposesStatusAllowedDecisionsAndDeclarations() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ACCEPTED);
        declaration(bid, DeclarationStage.HANDOVER, DeclarationStatus.SUPERSEDED, null);
        HandoverDeclarationEntity recent = declaration(bid, DeclarationStage.HANDOVER, DeclarationStatus.CONTESTED,
                DisputeTypes.HANDOVER_UNCONFIRMED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.HANDOVER_UNCONFIRMED);

        detail(dispute)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bidStatus").value("ACCEPTED"))
                .andExpect(jsonPath("$.parcelDecisionAllowed").value(true))
                .andExpect(jsonPath("$.allowedParcelDecisions[0]").value("HANDED_OVER"))
                .andExpect(jsonPath("$.allowedParcelDecisions[1]").value("NOT_HANDED_OVER"))
                .andExpect(jsonPath("$.allowedParcelDecisions.length()").value(2))
                .andExpect(jsonPath("$.declarations.length()").value(2))
                .andExpect(jsonPath("$.declarations[0].id").value(recent.getId().toString()))
                .andExpect(jsonPath("$.declarations[0].stage").value("HANDOVER"))
                .andExpect(jsonPath("$.declarations[0].status").value("CONTESTED"))
                .andExpect(jsonPath("$.declarations[0].disputeType").value("HANDOVER_UNCONFIRMED"))
                // Escalade de la tâche planifiée, personne n'a déclaré (recette du 01/12, D-6) ; declaredBy inchangé.
                .andExpect(jsonPath("$.declarations[0].automatic").value(true))
                .andExpect(jsonPath("$.declarations[0].declaredBy").value("SENDER"))
                .andExpect(jsonPath("$.declarations[0].declarationPhotoKey").doesNotExist());
    }

    @Test
    void detail_pickedUpBid_onlyDeliveredAllowed_andEveryAdvertisedDecisionIsAccepted() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.HANDED_OVER);
        declaration(bid, DeclarationStage.DELIVERY, DeclarationStatus.CONTESTED, DisputeTypes.DELIVERY_UNCONFIRMED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.DELIVERY_UNCONFIRMED);

        detail(dispute)
                .andExpect(jsonPath("$.bidStatus").value("HANDED_OVER"))
                .andExpect(jsonPath("$.allowedParcelDecisions.length()").value(1))
                .andExpect(jsonPath("$.allowedParcelDecisions[0]").value("DELIVERED"));
        // Une décision refusée par la fiche l'est aussi par l'endpoint (même règle).
        decide(dispute, "HANDED_OVER").andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("parcel-decision-incompatible"));
    }

    @Test
    void detail_resolvedDispute_parcelDecisionNotAllowed() throws Exception {
        BidEntity bid = bid(departedTrip(), BidStatus.ACCEPTED);
        DisputeEntity dispute = dispute(bid, DisputeTypes.HANDOVER_UNCONFIRMED);
        dispute.setStatus(DisputeTypes.STATUS_RESOLVED);
        disputeRepository.save(dispute);

        detail(dispute)
                .andExpect(jsonPath("$.parcelDecisionAllowed").value(false))
                .andExpect(jsonPath("$.allowedParcelDecisions.length()").value(0));
    }
}
