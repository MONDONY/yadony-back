package com.yadony.api.payments.supplement;

import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.BidSupplementSummaryPort;
import com.yadony.api.matching.BidSupplementView;
import com.yadony.api.payments.cash.PaymentMethod;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.yadony.api.payments.supplement.BidSupplementPricingTest.setId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BidSupplementSummaryAdapterTest {

    private static final Instant NOW = Instant.parse("2026-10-19T10:00:00Z");

    private final BidSupplementRepository repository = mock(BidSupplementRepository.class);
    private final StorageService storage = mock(StorageService.class);
    private final BidSupplementProperties properties = new BidSupplementProperties();
    private final BidSupplementRailHandler cardRail = mock(BidSupplementRailHandler.class);
    private final com.yadony.api.payments.amendment.BidAmendmentRepository amendments =
            mock(com.yadony.api.payments.amendment.BidAmendmentRepository.class);
    private final com.yadony.api.auth.UserRepository users = mock(com.yadony.api.auth.UserRepository.class);
    private final com.yadony.api.auth.UserEntity traveler = new com.yadony.api.auth.UserEntity();

    private final UUID travelerId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private BidEntity bid;
    private AnnouncementEntity announcement;
    private final List<BidSupplementEntity> stored = new ArrayList<>();

    @BeforeEach
    void setUp() {
        properties.setEnabled(true);
        when(cardRail.rail()).thenReturn(BidSupplementRail.STRIPE);
        when(cardRail.canRequest(any(), any())).thenReturn(true);
        when(storage.generatePresignedUrl(any(), any())).thenReturn("https://signed");
        bid = new BidEntity();
        setId(bid, UUID.randomUUID());
        bid.setSenderId(senderId);
        bid.setStatus(BidStatus.ACCEPTED);
        bid.setPaymentMethod(PaymentMethod.STRIPE);
        announcement = new AnnouncementEntity();
        announcement.setTravelerId(travelerId);
        announcement.setDepartureAt(OffsetDateTime.ofInstant(NOW.plusSeconds(86_400), ZoneOffset.UTC));
        when(repository.findByBidIdOrderByCreatedAtDesc(bid.getId())).thenReturn(stored);
        traveler.setStripeAccountId("acct_1");
        traveler.setStripeAccountStatus(com.yadony.api.auth.StripeAccountStatus.ONBOARDING_COMPLETE);
        when(users.findById(travelerId)).thenReturn(java.util.Optional.of(traveler));
    }

    private BidSupplementSummaryAdapter adapter(BidSupplementRailHandler... handlers) {
        return new BidSupplementSummaryAdapter(repository,
                new BidSupplementWindow(properties, Clock.fixed(NOW, ZoneOffset.UTC)), properties, List.of(handlers), storage,
                users, amendments);
    }

    private BidSupplementEntity add(BidSupplementStatus status, int minutesAgo) {
        BidSupplementEntity s = new BidSupplementEntity();
        setId(s, UUID.randomUUID());
        ReflectionTestUtils.setField(s, "createdAt", LocalDateTime.ofInstant(NOW, ZoneOffset.UTC).minusMinutes(minutesAgo));
        s.setBidId(bid.getId());
        s.setRail(BidSupplementRail.STRIPE);
        s.setStatus(status);
        s.setCurrency("EUR");
        s.setNetAmount(new BigDecimal("10.00"));
        s.setCommissionAmount(new BigDecimal("1.00"));
        s.setGrossAmount(new BigDecimal("11.00"));
        s.setReasonCode(BidSupplementReason.EXTRA_WEIGHT);
        s.setPhotoKey("tracking/" + bid.getId() + "/1.jpg");
        s.setExpiresAt(LocalDateTime.ofInstant(NOW, ZoneOffset.UTC).plusHours(1));
        stored.add(s);
        return s;
    }

    @Test
    void voyageur_sansDemande_peutDemander() {
        BidSupplementView v = adapter(cardRail).view(bid, announcement, travelerId, null);
        assertThat(v.supplement()).isNull();
        assertThat(v.requestAllowed()).isTrue();
        assertThat(v.paidGross()).isNull();
    }

    @Test
    void droitDeDemander_faux_horsConditions() {
        assertThat(adapter(cardRail).view(bid, announcement, senderId, null).requestAllowed())
                .as("l'expéditeur").isFalse();
        assertThat(adapter(cardRail).view(bid, announcement, null, null).requestAllowed())
                .as("appelant inconnu").isFalse();
        assertThat(adapter().view(bid, announcement, travelerId, null).requestAllowed())
                .as("rail sans composant").isFalse();

        bid.setPaymentMethod(PaymentMethod.WAVE);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).requestAllowed())
                .as("rail hérité").isFalse();
        bid.setPaymentMethod(PaymentMethod.STRIPE);

        bid.setStatus(BidStatus.IN_TRANSIT);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).requestAllowed())
                .as("colis parti").isFalse();
        bid.setStatus(BidStatus.ACCEPTED);

        properties.setEnabled(false);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).requestAllowed())
                .as("interrupteur coupé").isFalse();
    }

    @Test
    void voyageurSansCompteDeVersementSurLeRail_pasDeBouton() {
        traveler.setStripeAccountId(null);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).requestAllowed()).isFalse();
    }

    @Test
    void demandeActive_ouPlafondAtteint_plusDeDemande() {
        add(BidSupplementStatus.PROPOSED, 5);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).requestAllowed()).isFalse();

        stored.clear();
        add(BidSupplementStatus.DECLINED, 30);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).requestAllowed()).isTrue();
        add(BidSupplementStatus.EXPIRED, 10);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).requestAllowed()).isFalse();
    }

    @Test
    void modificationDuColisOuverte_plusDeDemande() {
        when(amendments.existsByBidIdAndStatusIn(bid.getId(),
                com.yadony.api.payments.amendment.BidAmendmentStatus.OPEN)).thenReturn(true);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).requestAllowed()).isFalse();
    }

    @Test
    void modificationDuColisOuverte_lueParLotDansLesListes() {
        UUID other = UUID.randomUUID();
        when(repository.findByBidIdIn(anyList())).thenReturn(List.of());
        when(amendments.findBidIdsByBidIdInAndStatusIn(anyList(),
                org.mockito.ArgumentMatchers.eq(com.yadony.api.payments.amendment.BidAmendmentStatus.OPEN)))
                .thenReturn(List.of(bid.getId()));
        BidSupplementSummaryAdapter adapter = adapter(cardRail);

        BidSupplementSummaryPort.Prefetch prefetch = adapter.prefetch(List.of(bid.getId(), other));

        assertThat(adapter.view(bid, announcement, travelerId, prefetch).requestAllowed()).isFalse();
        verify(amendments, never()).existsByBidIdAndStatusIn(any(), any());
    }

    @Test
    void afficheLActif_sinonLeDernierClos() {
        add(BidSupplementStatus.DECLINED, 30);
        BidSupplementEntity active = add(BidSupplementStatus.PROPOSED, 40);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).supplement().id()).isEqualTo(active.getId());

        stored.clear();
        add(BidSupplementStatus.DECLINED, 30);
        BidSupplementEntity latest = add(BidSupplementStatus.EXPIRED, 10);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).supplement().id()).isEqualTo(latest.getId());
    }

    @Test
    void photoPurgee_plusDUrl() {
        BidSupplementEntity s = add(BidSupplementStatus.PAID_OUT, 5);
        s.markPhotoPurged(LocalDateTime.ofInstant(NOW, ZoneOffset.UTC));
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).supplement().photoUrl()).isNull();
    }

    @Test
    void expediteur_neVoitQueLeBrut() {
        add(BidSupplementStatus.PROPOSED, 5);

        BidSupplementView v = adapter(cardRail).view(bid, announcement, senderId, null);

        assertThat(v.supplement().grossAmount()).isEqualByComparingTo("11.00");
        assertThat(v.supplement().netAmount()).isNull();
        assertThat(v.supplement().commissionAmount()).isNull();
        assertThat(v.supplement().blocksHandover()).isTrue();
    }

    @Test
    void demandeEchueNonEncoreFermee_neBloquePlusLaRemise() {
        BidSupplementEntity s = add(BidSupplementStatus.PROPOSED, 130);
        s.setExpiresAt(LocalDateTime.ofInstant(NOW, ZoneOffset.UTC).minusMinutes(1));
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).supplement().blocksHandover()).isFalse();

        s.setStatus(BidSupplementStatus.PAYMENT_PENDING);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).supplement().blocksHandover())
                .as("paiement en vol").isTrue();
    }

    @Test
    void montantsPayes_seulementPourUnSupplementPayeNonRembourse() {
        BidSupplementEntity s = add(BidSupplementStatus.PROPOSED, 5);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).paidGross()).isNull();

        for (BidSupplementStatus paid : List.of(BidSupplementStatus.PAID, BidSupplementStatus.PAYOUT_PENDING,
                BidSupplementStatus.PAID_OUT)) {
            s.setStatus(paid);
            BidSupplementView v = adapter(cardRail).view(bid, announcement, travelerId, null);
            assertThat(v.paidGross()).as(paid.name()).isEqualByComparingTo("11.00");
            assertThat(v.paidNet()).as(paid.name()).isEqualByComparingTo("10.00");
        }
        s.setStatus(BidSupplementStatus.REFUND_PENDING);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).paidGross()).isNull();
    }

    @Test
    void liste_unePrechargeEtAucuneLectureParColis() {
        BidSupplementEntity s = add(BidSupplementStatus.PAID, 5);
        when(repository.findByBidIdIn(anyList())).thenReturn(List.of(s));
        BidSupplementSummaryAdapter adapter = adapter(cardRail);

        BidSupplementSummaryPort.Prefetch prefetch = adapter.prefetch(List.of(bid.getId(), UUID.randomUUID()));
        BidSupplementView v = adapter.view(bid, announcement, travelerId, prefetch);

        assertThat(v.supplement().id()).isEqualTo(s.getId());
        verify(repository, never()).findByBidIdOrderByCreatedAtDesc(any());
    }

    @Test
    void refusDuColis_excuseApresUnSupplementRefuseExpireOuEnAttente() {
        BidSupplementSummaryAdapter adapter = adapter(cardRail);
        assertThat(adapter.excusesParcelRefusal(bid.getId())).isFalse();
        add(BidSupplementStatus.DECLINED, 10);
        assertThat(adapter.excusesParcelRefusal(bid.getId())).isTrue();
        stored.get(0).setStatus(BidSupplementStatus.EXPIRED);
        assertThat(adapter.excusesParcelRefusal(bid.getId())).isTrue();
        stored.get(0).setStatus(BidSupplementStatus.WITHDRAWN);
        assertThat(adapter.excusesParcelRefusal(bid.getId())).isFalse();
        BidSupplementEntity latest = add(BidSupplementStatus.PAYMENT_PENDING, 1);
        stored.get(0).setStatus(BidSupplementStatus.DECLINED);
        assertThat(adapter.excusesParcelRefusal(bid.getId())).as("la dernière demande compte").isFalse();
        // Décision du propriétaire : une demande encore ouverte excuse aussi le refus.
        latest.setStatus(BidSupplementStatus.PROPOSED);
        assertThat(adapter.excusesParcelRefusal(bid.getId())).isTrue();
        latest.setStatus(BidSupplementStatus.COMMISSION_PENDING);
        assertThat(adapter.excusesParcelRefusal(bid.getId())).isTrue();
    }

    // ── Rail espèces (B4) ────────────────────────────────────────────────────

    @Test
    void especes_boutonSeulementSiLeVoyageurPeutPayerLaCommission() {
        BidSupplementRailHandler cash = mock(BidSupplementRailHandler.class);
        when(cash.rail()).thenReturn(BidSupplementRail.CASH);
        bid.setPaymentMethod(PaymentMethod.CASH);
        bid.setCurrency("EUR");
        traveler.setStripeAccountId(null);
        when(cash.canRequest(traveler, "EUR")).thenReturn(false, true);

        assertThat(adapter(cash).view(bid, announcement, travelerId, null).requestAllowed())
                .as("ni solde ni carte commission").isFalse();
        assertThat(adapter(cash).view(bid, announcement, travelerId, null).requestAllowed()).isTrue();
    }

    /** Shopping lot 4 : pas de bouton « Demander un supplément » sur une commande en ligne payée à la livraison. */
    @Test
    void commandeEnLigneEnEspecesALaLivraison_pasDeBouton_carteInchangee() {
        BidSupplementRailHandler cash = mock(BidSupplementRailHandler.class);
        when(cash.rail()).thenReturn(BidSupplementRail.CASH);
        lenient().when(cash.canRequest(any(), any())).thenReturn(true);
        bid.setParcelKind(com.yadony.api.matching.ParcelKind.SHOPPING);
        bid.setPaymentMethod(PaymentMethod.CASH);
        bid.setCurrency("EUR");

        assertThat(adapter(cash).view(bid, announcement, travelerId, null).requestAllowed()).isFalse();

        bid.setPaymentMethod(PaymentMethod.STRIPE);
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).requestAllowed()).isTrue();
    }

    @Test
    void especes_expediteurNeVoitPasUneDemandeQuiNeLuiAJamaisEteAdressee() {
        BidSupplementEntity pending = add(BidSupplementStatus.COMMISSION_PENDING, 5);
        pending.setRail(BidSupplementRail.CASH);

        assertThat(adapter(cardRail).view(bid, announcement, senderId, null).supplement()).isNull();
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).supplement().status())
                .isEqualTo("COMMISSION_PENDING");

        stored.clear();
        BidSupplementEntity declined = add(BidSupplementStatus.DECLINED, 30);
        BidSupplementEntity failed = add(BidSupplementStatus.CANCELLED, 10);
        failed.setClosedReason(BidSupplementCashLedger.COMMISSION_FAILED);

        assertThat(adapter(cardRail).view(bid, announcement, senderId, null).supplement().id())
                .as("le dernier clos qu'il a vu").isEqualTo(declined.getId());
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).supplement().id())
                .isEqualTo(failed.getId());
    }

    @Test
    void especes_demandesJamaisProposeesHorsPlafond() {
        add(BidSupplementStatus.DECLINED, 40);
        add(BidSupplementStatus.CANCELLED, 30).setClosedReason(BidSupplementCashLedger.COMMISSION_NOT_CONFIRMED);
        add(BidSupplementStatus.WITHDRAWN, 20).setClosedReason("WITHDRAWN_BEFORE_COMMISSION");

        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).requestAllowed()).isTrue();
        add(BidSupplementStatus.WITHDRAWN, 10).setClosedReason("WITHDRAWN_BY_TRAVELER");
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).requestAllowed()).isFalse();
    }

    @Test
    void especes_demandeAnnuleeAvantSaCommissionParLaFinDuColis_invisiblePourLExpediteur() {
        BidSupplementEntity s = add(BidSupplementStatus.CANCELLED, 5);
        s.setRail(BidSupplementRail.CASH);
        s.setClosedReason(BidSupplementCashLedger.COMMISSION_NOT_CONFIRMED);

        assertThat(adapter(cardRail).view(bid, announcement, senderId, null).supplement()).isNull();
        assertThat(adapter(cardRail).view(bid, announcement, travelerId, null).supplement().status())
                .isEqualTo("CANCELLED");
    }
}
