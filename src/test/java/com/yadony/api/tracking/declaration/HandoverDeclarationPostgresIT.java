package com.yadony.api.tracking.declaration;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Table {@code handover_declarations} (V404) sur PostgreSQL embarqué, toutes migrations Flyway et
 * {@code ddl-auto=validate} : le schéma colle à l'entité, l'index unique partiel n'autorise qu'une
 * déclaration ouverte par colis et par étape, et le journal de suivi accepte la provenance DECLARATION.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@DisplayName("Déclarations de remise et de livraison sur PostgreSQL (V404)")
class HandoverDeclarationPostgresIT {

    private static EmbeddedPostgres postgres;

    @Autowired JdbcTemplate jdbc;
    @Autowired HandoverDeclarationRepository repository;

    private UUID traveler;
    private UUID sender;
    private UUID announcement;
    private UUID bid;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) postgres.close();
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

    @BeforeEach
    void seed() {
        traveler = user("t");
        sender = user("s");
        announcement = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO announcements (id, traveler_id, departure_city, arrival_city, departure_date,
                  available_kg, price_per_kg, transport_mode, total_kg,
                  pickup_address_label, pickup_lat, pickup_lng,
                  delivery_address_label, delivery_lat, delivery_lng, status, created_at, updated_at)
                VALUES (?, ?, 'Paris', 'Dakar', CURRENT_DATE + 10, 20.00, 8.00, 'PLANE', 20.00,
                  '12 rue de Paris', 48.8566, 2.3522, 'Plateau, Dakar', 14.69, -17.44, 'ACTIVE', now(), now())
                """, announcement, traveler);
        bid = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO bids (id, announcement_id, sender_id, weight_kg, description,
                  recipient_name, recipient_phone, status, created_at, updated_at)
                VALUES (?, ?, ?, 5.00, 'Vetements', 'Aminata', '+221701234567', 'ACCEPTED', now(), now())
                """, bid, announcement, sender);
    }

    private UUID user(String prefix) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO users (id, firebase_uid, username, status, kyc_status)
                VALUES (?, ?, ?, 'ACTIVE', 'VERIFIED')
                """, id, "uid-decl-" + id, (prefix + id.toString().replace("-", "")).substring(0, 20));
        return id;
    }

    private void insertDeclaration(String stage, String status) {
        jdbc.update("""
                INSERT INTO handover_declarations (id, bid_id, announcement_id, stage, declared_by, declarer_id,
                  status, declared_at, reminder_count, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'SENDER', ?, ?, now(), 0, now(), now())
                """, UUID.randomUUID(), bid, announcement, stage, sender, status);
    }

    @Test
    @DisplayName("la migration s'applique et l'entité passe la validation Hibernate du schéma")
    void migrationApplies_andEntityValidates() {
        assertThat(repository.findAll()).isNotNull();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.columns WHERE table_name = 'users' "
                        + "AND column_name = 'pending_confirmations_seen_at'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.columns WHERE table_name = 'handover_declarations' "
                        + "AND column_name = 'notice_acknowledged_at'", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("l'entité s'écrit et se relit, et les requêtes du dépôt filtrent sur les statuts ouverts")
    void entityRoundTrip_andRepositoryQueries() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        HandoverDeclarationEntity e = new HandoverDeclarationEntity();
        e.setBidId(bid);
        e.setAnnouncementId(announcement);
        e.setStage(DeclarationStage.DELIVERY);
        e.setDeclaredBy(DeclarationParty.TRAVELER);
        e.setDeclarerId(traveler);
        e.setStatus(DeclarationStatus.PENDING);
        e.setDeclaredAt(now.minusHours(80));
        e.setAutoConfirmAt(now.minusMinutes(1));
        e.setNextReminderAt(now.minusMinutes(1));
        repository.saveAndFlush(e);

        assertThat(repository.findOpenByBidIdAndStage(bid, DeclarationStage.DELIVERY)).get()
                .extracting(HandoverDeclarationEntity::getId).isEqualTo(e.getId());
        assertThat(repository.findOpenByBidIdAndStage(bid, DeclarationStage.HANDOVER)).isEmpty();
        assertThat(repository.findByIdIn(java.util.List.of(e.getId()))).hasSize(1);
        assertThat(repository.findDueReminders(now)).extracting(HandoverDeclarationEntity::getId)
                .contains(e.getId());
        assertThat(repository.findDueAutoConfirm(now)).extracting(HandoverDeclarationEntity::getId)
                .contains(e.getId());

        e.setStatus(DeclarationStatus.CONFIRMED);
        repository.saveAndFlush(e);
        assertThat(repository.findOpenByBidIdAndStage(bid, DeclarationStage.DELIVERY)).isEmpty();
        assertThat(repository.findDueReminders(now)).extracting(HandoverDeclarationEntity::getId)
                .doesNotContain(e.getId());
        assertThat(repository.findDueAutoConfirm(now)).extracting(HandoverDeclarationEntity::getId)
                .doesNotContain(e.getId());

        e.setStatus(DeclarationStatus.CONTESTED);
        e.setDisputeType("DELIVERY_UNCONFIRMED");
        repository.saveAndFlush(e);
        assertThat(repository.findByBidIdAndStageAndStatus(bid, DeclarationStage.DELIVERY,
                DeclarationStatus.CONTESTED)).singleElement()
                .extracting(HandoverDeclarationEntity::getDisputeType).isEqualTo("DELIVERY_UNCONFIRMED");
        assertThat(repository.findByBidIdAndStageAndStatus(bid, DeclarationStage.HANDOVER,
                DeclarationStatus.CONTESTED)).isEmpty();
    }

    /**
     * Revue finale, Important 1 : une remise CONTESTED n'est un avis de démenti pour l'expéditeur que si le voyageur a
     * démenti ({@code HANDOVER_DENIED}) ; une escalade faute de confirmation ({@code HANDOVER_UNCONFIRMED}) n'est jamais
     * listée.
     */
    @Test
    @DisplayName("liste en attente : une remise contestée n'est un avis que sur démenti du voyageur")
    void findPendingFor_contestedHandover_listedOnlyOnDenial() {
        HandoverDeclarationEntity escalated = saved(DeclarationStage.HANDOVER, DeclarationStatus.CONTESTED,
                "HANDOVER_UNCONFIRMED");
        HandoverDeclarationEntity denied = saved(DeclarationStage.HANDOVER, DeclarationStatus.CONTESTED,
                "HANDOVER_DENIED");

        assertThat(repository.findPendingFor(sender)).extracting(HandoverDeclarationEntity::getId)
                .contains(denied.getId())
                .doesNotContain(escalated.getId());
    }

    @Test
    @DisplayName("déclarations closes par la résolution d'un litige : même type de litige, CONTESTED ou DENIED")
    void findByBidIdAndDisputeTypeAndStatusIn_filtersOnTypeAndStatus() {
        HandoverDeclarationEntity escalated = saved(DeclarationStage.HANDOVER, DeclarationStatus.CONTESTED,
                "HANDOVER_UNCONFIRMED");
        HandoverDeclarationEntity denied = saved(DeclarationStage.HANDOVER, DeclarationStatus.DENIED,
                "HANDOVER_DENIED");
        saved(DeclarationStage.HANDOVER, DeclarationStatus.SUPERSEDED, "HANDOVER_UNCONFIRMED");
        java.util.List<DeclarationStatus> statuses = java.util.List.of(DeclarationStatus.CONTESTED,
                DeclarationStatus.DENIED);

        assertThat(repository.findByBidIdAndDisputeTypeAndStatusIn(bid, "HANDOVER_UNCONFIRMED", statuses))
                .extracting(HandoverDeclarationEntity::getId).containsExactly(escalated.getId());
        assertThat(repository.findByBidIdAndDisputeTypeAndStatusIn(bid, "HANDOVER_DENIED", statuses))
                .extracting(HandoverDeclarationEntity::getId).containsExactly(denied.getId());
        assertThat(repository.findByBidIdAndDisputeTypeAndStatusIn(bid, "DELIVERY_UNCONFIRMED", statuses)).isEmpty();
    }

    private HandoverDeclarationEntity saved(DeclarationStage stage, DeclarationStatus status, String disputeType) {
        HandoverDeclarationEntity e = new HandoverDeclarationEntity();
        e.setBidId(bid);
        e.setAnnouncementId(announcement);
        e.setStage(stage);
        e.setDeclaredBy(stage == DeclarationStage.HANDOVER ? DeclarationParty.SENDER : DeclarationParty.TRAVELER);
        e.setDeclarerId(stage == DeclarationStage.HANDOVER ? sender : traveler);
        e.setStatus(status);
        e.setDisputeType(disputeType);
        return repository.saveAndFlush(e);
    }

    @Test
    @DisplayName("une seconde déclaration ouverte pour le même colis et la même étape est refusée")
    void secondOpenDeclarationForSameBidAndStage_isRejected() {
        insertDeclaration("HANDOVER", "PENDING");

        assertThatThrownBy(() -> insertDeclaration("HANDOVER", "PENDING"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertDeclaration("HANDOVER", "ASKED"))
                .isInstanceOf(DataIntegrityViolationException.class);
        // L'autre étape du même colis reste libre.
        assertThatCode(() -> insertDeclaration("DELIVERY", "PENDING")).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("une déclaration close ne bloque pas une nouvelle déclaration")
    void closedDeclarationDoesNotBlockNewOne() {
        insertDeclaration("HANDOVER", "WITHDRAWN");

        assertThatCode(() -> insertDeclaration("HANDOVER", "PENDING")).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("le journal de suivi accepte la provenance DECLARATION et refuse une provenance inconnue")
    void trackingEventAcceptsDeclarationScanMethod() {
        assertThatCode(() -> jdbc.update("""
                INSERT INTO tracking_events (id, bid_id, event_type, scanned_at, scan_method)
                VALUES (?, ?, 'DEPART', now(), 'DECLARATION')
                """, UUID.randomUUID(), bid)).doesNotThrowAnyException();
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO tracking_events (id, bid_id, event_type, scanned_at, scan_method)
                VALUES (?, ?, 'DEPART', now(), 'TELEPATHY')
                """, UUID.randomUUID(), bid)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("les candidats de la tâche des relances : question de remise, litige de remise, question de livraison")
    void reminderCandidateQueries() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        java.time.LocalDate today = now.toLocalDate();

        // Question de remise : date limite connue et échue à la borne, aucune déclaration, remise non scannée.
        jdbc.update("UPDATE bids SET handover_deadline = ? WHERE id = ?", now.plusHours(1), bid);
        LocalDateTime cooldown = now.minusHours(24);
        assertThat(repository.findHandoverAskCandidates(now.plusHours(2), cooldown)).contains(bid);
        assertThat(repository.findHandoverAskCandidates(now.plusMinutes(30), cooldown)).doesNotContain(bid);
        // Toute déclaration bloque, sauf une déclaration retirée dont la réponse date de plus de 24 h.
        insertDeclaration("HANDOVER", "PENDING");
        assertThat(repository.findHandoverAskCandidates(now.plusHours(2), cooldown)).doesNotContain(bid);
        jdbc.update("UPDATE handover_declarations SET status = 'WITHDRAWN', responded_at = ? WHERE bid_id = ?",
                now.minusHours(2), bid);
        assertThat(repository.findHandoverAskCandidates(now.plusHours(2), cooldown)).doesNotContain(bid);
        // Refusée il y a 3 jours, retirée il y a 1 h : le retrait date `responded_at`, pas la nouvelle question.
        jdbc.update("UPDATE handover_declarations SET responded_at = ? WHERE bid_id = ?", now.minusHours(1), bid);
        assertThat(repository.findHandoverAskCandidates(now.plusHours(2), cooldown)).doesNotContain(bid);
        jdbc.update("UPDATE handover_declarations SET responded_at = ? WHERE bid_id = ?", now.minusHours(25), bid);
        assertThat(repository.findHandoverAskCandidates(now.plusHours(2), cooldown)).contains(bid);
        jdbc.update("UPDATE handover_declarations SET status = 'CONTESTED' WHERE bid_id = ?", bid);
        assertThat(repository.findHandoverAskCandidates(now.plusHours(2), cooldown)).doesNotContain(bid);
        jdbc.update("DELETE FROM handover_declarations WHERE bid_id = ?", bid);
        jdbc.update("INSERT INTO tracking_events (id, bid_id, event_type, scanned_at) VALUES (?, ?, 'DEPART', now())",
                UUID.randomUUID(), bid);
        assertThat(repository.findHandoverAskCandidates(now.plusHours(2), cooldown)).doesNotContain(bid);
        jdbc.update("DELETE FROM tracking_events WHERE bid_id = ?", bid);

        // Litige de remise : trajet parti à la date donnée, ni DEPART ni litige déjà ouvert (CONTESTED, DENIED).
        jdbc.update("UPDATE announcements SET departure_date = ? WHERE id = ?", today.minusDays(2), announcement);
        assertThat(repository.findHandoverEscalationCandidates(today.minusDays(1))).contains(bid);
        assertThat(repository.findHandoverEscalationCandidates(today.minusDays(3))).doesNotContain(bid);
        insertDeclaration("HANDOVER", "PENDING");
        assertThat(repository.findHandoverEscalationCandidates(today.minusDays(1))).contains(bid);
        jdbc.update("UPDATE handover_declarations SET status = 'DENIED' WHERE bid_id = ?", bid);
        assertThat(repository.findHandoverEscalationCandidates(today.minusDays(1))).doesNotContain(bid);
        jdbc.update("UPDATE handover_declarations SET status = 'CONTESTED' WHERE bid_id = ?", bid);
        assertThat(repository.findHandoverEscalationCandidates(today.minusDays(1))).doesNotContain(bid);
        jdbc.update("DELETE FROM handover_declarations WHERE bid_id = ?", bid);
        jdbc.update("INSERT INTO tracking_events (id, bid_id, event_type, scanned_at) VALUES (?, ?, 'DEPART', now())",
                UUID.randomUUID(), bid);
        assertThat(repository.findHandoverEscalationCandidates(today.minusDays(1))).doesNotContain(bid);
        jdbc.update("DELETE FROM tracking_events WHERE bid_id = ?", bid);

        // Question de livraison : colis en route, jour d'arrivée passé (date max, sinon arrivée, sinon départ).
        assertThat(repository.findDeliveryAskCandidates(today, cooldown)).doesNotContain(bid); // encore ACCEPTED
        jdbc.update("UPDATE bids SET status = 'IN_TRANSIT' WHERE id = ?", bid);
        assertThat(repository.findDeliveryAskCandidates(today, cooldown)).contains(bid); // départ en date d'hier ou avant
        jdbc.update("UPDATE announcements SET arrival_date = ? WHERE id = ?", today.plusDays(3), announcement);
        assertThat(repository.findDeliveryAskCandidates(today, cooldown)).doesNotContain(bid);
        jdbc.update("UPDATE announcements SET transport_mode = 'BOAT', arrival_date = ?, arrival_date_max = ? "
                + "WHERE id = ?", today.minusDays(1), today.plusDays(2), announcement);
        assertThat(repository.findDeliveryAskCandidates(today, cooldown)).doesNotContain(bid);
        jdbc.update("UPDATE announcements SET transport_mode = 'PLANE', arrival_date_max = NULL WHERE id = ?",
                announcement);
        assertThat(repository.findDeliveryAskCandidates(today, cooldown)).contains(bid);
        insertDeclaration("DELIVERY", "WITHDRAWN");
        jdbc.update("UPDATE handover_declarations SET responded_at = ? WHERE bid_id = ?", now.minusHours(2), bid);
        assertThat(repository.findDeliveryAskCandidates(today, cooldown)).doesNotContain(bid);
        jdbc.update("UPDATE handover_declarations SET responded_at = ? WHERE bid_id = ?", now.minusHours(1), bid);
        assertThat(repository.findDeliveryAskCandidates(today, cooldown)).doesNotContain(bid);
        jdbc.update("UPDATE handover_declarations SET responded_at = ? WHERE bid_id = ?", now.minusHours(25), bid);
        assertThat(repository.findDeliveryAskCandidates(today, cooldown)).contains(bid);
        jdbc.update("UPDATE handover_declarations SET status = 'CONTESTED' WHERE bid_id = ?", bid);
        assertThat(repository.findDeliveryAskCandidates(today, cooldown)).doesNotContain(bid);
    }
}
