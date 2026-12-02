package com.yadony.api.payments.hold;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserService;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.CompanyPolicy;
import com.yadony.api.gppro.CompanyProofRepository;
import com.yadony.api.gppro.CompanyProofService;
import com.yadony.api.gppro.CompanyProofState;
import com.yadony.api.gppro.GpProAdminService;
import com.yadony.api.gppro.GpProApplicationEntity;
import com.yadony.api.gppro.GpProApplicationRepository;
import com.yadony.api.gppro.GpProApplicationService;
import com.yadony.api.gppro.GpProApplicationSource;
import com.yadony.api.gppro.GpProApplicationStatus;
import com.yadony.api.gppro.GpProTravelFrequency;
import com.yadony.api.gppro.dto.CompanyProofRequest;
import com.yadony.api.gppro.events.GpProStatusChangedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.DeliveryEventListener;
import com.yadony.api.payments.EscrowReleaseOutcome;
import com.yadony.api.payments.PaymentEntity;
import com.yadony.api.payments.PaymentRepository;
import com.yadony.api.payments.PaymentStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * Parcours réel (H2, sans transaction de test : les écouteurs après validation s'exécutent) : une société validée
 * sans justificatif est gelée et son premier versement retenu ; l'acceptation du justificatif lève le gel et prévient
 * la société, sans rien verser seul ; un ancien GP Pro validé avec numéro n'est jamais gelé ni relancé.
 */
@SpringBootTest
@ActiveProfiles("test")
class CompanyProofHoldTest {

    private static final String NUMBER = "CI-ABJ-2024-B-12345";

    @Autowired UserRepository userRepository;
    @Autowired GpProApplicationRepository applications;
    @Autowired GpProAdminService gpProAdmin;
    @Autowired GpProApplicationService gpProApplications;
    @Autowired UserService userService;
    @Autowired ApplicationEventPublisher events;
    @Autowired TransactionTemplate tx;
    @Autowired CompanyProofService companyProofs;
    @Autowired CompanyProofRepository proofRepository;
    @Autowired CompanyPolicy companyPolicy;
    @Autowired PayoutHoldPolicy holdPolicy;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired PaymentRepository paymentRepository;
    @Autowired DeliveryEventListener deliveryEventListener;
    @Autowired JdbcTemplate jdbc;
    @SpyBean UserRepository spyUsers;

    private final UUID adminId = UUID.randomUUID();

    @org.springframework.beans.factory.annotation.Autowired org.springframework.jdbc.core.JdbcTemplate cleanupJdbc;

    @org.junit.jupiter.api.AfterEach
    void wipeCompanyRows() {
        com.yadony.api.common.CompanyTestData.wipe(cleanupJdbc);
    }

    @BeforeEach
    void setUp() {
        // H2 ne connaît pas « FOR NO KEY UPDATE » : le verrou devient une lecture simple.
        doAnswer(inv -> spyUsers.findById(inv.getArgument(0))).when(spyUsers).findByIdForUpdate(any());
    }

    private UserEntity persistUser(String prefix) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-" + prefix + "-" + suffix);
        u.setUsername(prefix + suffix);
        u.setFirstName("Awa");
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.VERIFIED);
        u.setRoles(new HashSet<>(Set.of(Role.TRAVELER, Role.SENDER)));
        return userRepository.saveAndFlush(u);
    }

    /** GP Pro validé par l'admin depuis une demande de société (raison sociale et pays, numéro facultatif). */
    private UserEntity approvedCompany(String number) {
        return approve(persistUser("cph"), "Acme Transit", "CI", number);
    }

    private UserEntity approve(UserEntity u, String name, String country, String number) {
        GpProApplicationEntity a = new GpProApplicationEntity();
        a.setUserId(u.getId());
        a.setStatus(GpProApplicationStatus.PENDING);
        a.setSource(GpProApplicationSource.PROFILE);
        a.setTravelFrequency(GpProTravelFrequency.WEEKLY);
        a.setCommercialName(name);
        a.setBusinessRegistrationNumber(number);
        a.setBusinessCountry(country);
        a = applications.saveAndFlush(a);
        gpProAdmin.approve(a.getId(), adminId);
        return userRepository.findById(u.getId()).orElseThrow();
    }

    private UUID latestProofId(UUID userId) {
        return proofRepository.findFirstByUserIdOrderByCreatedAtDesc(userId).orElseThrow().getId();
    }

    private Object proofDeletedAt(UUID proofId) {
        return jdbc.queryForObject("SELECT deleted_at FROM company_proofs WHERE id = ?", Object.class, proofId);
    }

    /** Colis en cours sur un trajet de la société, payé par carte et en séquestre. */
    private BidEntity escrowedParcel(UserEntity company, UserEntity sender) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(company.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(LocalDate.now().plusDays(7));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Paris CDG");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Plateau");
        a.setDeliveryLat(new BigDecimal("5.320000"));
        a.setDeliveryLng(new BigDecimal("-4.020000"));
        a.setAvailableKg(new BigDecimal("10.00"));
        a.setTotalKg(new BigDecimal("10.00"));
        a.setPricePerKg(new BigDecimal("5.00"));
        a.setStatus(AnnouncementStatus.ACTIVE);
        a = announcementRepository.save(a);
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(a.getId());
        bid.setSenderId(sender.getId());
        bid.setWeightKg(new BigDecimal("5.00"));
        bid.setStatus(BidStatus.IN_TRANSIT);
        bid = bidRepository.save(bid);
        PaymentEntity p = new PaymentEntity();
        p.setBidId(bid.getId());
        p.setStripePaymentIntentId("pi_" + UUID.randomUUID());
        p.setAmount(new BigDecimal("50.00"));
        p.setCommissionAmount(new BigDecimal("6.00"));
        p.setStatus(PaymentStatus.ESCROW);
        paymentRepository.saveAndFlush(p);
        return bid;
    }

    private Object payoutHeldAt(UUID bidId) {
        return jdbc.queryForObject("SELECT payout_held_at FROM payments WHERE bid_id = ?", Object.class, bidId);
    }

    private String paymentStatus(UUID bidId) {
        return jdbc.queryForObject("SELECT status FROM payments WHERE bid_id = ?", String.class, bidId);
    }

    private List<String> notificationTypes(UUID userId) {
        return jdbc.queryForList("SELECT type FROM notifications WHERE user_id = ?", String.class, userId);
    }

    @Test
    void new_company_without_proof_gets_COMPANY_PROOF_MISSING_hold_and_first_delivery_payout_is_held() {
        UserEntity company = approvedCompany(null);

        assertThat(companyPolicy.isCompany(company)).isTrue();
        assertThat(companyPolicy.hasProof(company)).isFalse();
        assertThat(holdPolicy.isHeld(company.getId())).isTrue();
        assertThat(holdPolicy.statusOf(company.getId()).reasons())
                .containsExactly(PayoutHoldReason.COMPANY_PROOF_MISSING);
        assertThat(companyProofs.stateOf(company)).isEqualTo(CompanyProofState.NONE);

        BidEntity bid = escrowedParcel(company, persistUser("cphs"));
        EscrowReleaseOutcome outcome = deliveryEventListener.releaseAfterLateEscrow(
                bid.getId(), bid.getSenderId(), company.getId(), "late-escrow");

        assertThat(outcome).isEqualTo(EscrowReleaseOutcome.PAYOUT_HELD);
        assertThat(payoutHeldAt(bid.getId())).isNotNull();
        assertThat(paymentStatus(bid.getId())).isEqualTo("ESCROW");
    }

    @Test
    void accept_releases_hold_and_notifies() {
        UserEntity company = approvedCompany(null);
        BidEntity bid = escrowedParcel(company, persistUser("cphs"));
        deliveryEventListener.releaseAfterLateEscrow(bid.getId(), bid.getSenderId(), company.getId(), "late-escrow");

        assertThat(companyProofs.submit(company.getFirebaseUid(), new CompanyProofRequest(NUMBER, null))
                .companyProofState()).isEqualTo(CompanyProofState.PENDING);
        UUID proofId = proofRepository.findFirstByUserIdOrderByCreatedAtDesc(company.getId()).orElseThrow().getId();

        companyProofs.accept(proofId, adminId);

        UserEntity reloaded = userRepository.findById(company.getId()).orElseThrow();
        assertThat(holdPolicy.isHeld(company.getId())).isFalse();
        assertThat(companyPolicy.hasProof(reloaded)).isTrue();
        // Le numéro accepté rejoint le compte : c'est la colonne que lit la déclaration DAC7.
        assertThat(reloaded.getBusinessRegistrationNumber()).isEqualTo(NUMBER);
        assertThat(companyProofs.stateOf(reloaded)).isEqualTo(CompanyProofState.ACCEPTED);
        assertThat(notificationTypes(company.getId())).contains("COMPANY_PROOF_ACCEPTED");
        // Rien ne repart seul : le versement retenu attend toujours l'admin.
        assertThat(payoutHeldAt(bid.getId())).isNotNull();
        assertThat(paymentStatus(bid.getId())).isEqualTo("ESCROW");
    }

    @Test
    void grandfathered_gp_pro_with_number_has_proof_and_is_never_held() {
        UserEntity company = approvedCompany("SIREN 552 100 554");

        assertThat(companyPolicy.isCompany(company)).isTrue();
        assertThat(companyPolicy.hasProof(company)).isTrue();
        assertThat(holdPolicy.isHeld(company.getId())).isFalse();
        assertThat(companyProofs.stateOf(company)).isEqualTo(CompanyProofState.NOT_REQUIRED);
        assertThat(companyProofs.companiesDueForReminder()).doesNotContain(company.getId());
        assertThat(companyProofs.remindIfDue(company.getId())).isFalse();
        assertThatThrownBy(() -> companyProofs.submit(company.getFirebaseUid(), new CompanyProofRequest(NUMBER, null)))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("company-proof-not-required"));
    }

    @Test
    void refused_proof_keeps_the_hold_and_lets_the_company_submit_again() {
        UserEntity company = approvedCompany(null);
        companyProofs.submit(company.getFirebaseUid(), new CompanyProofRequest(NUMBER, null));
        UUID first = proofRepository.findFirstByUserIdOrderByCreatedAtDesc(company.getId()).orElseThrow().getId();

        companyProofs.refuse(first, adminId, "Numéro introuvable au registre");

        assertThat(holdPolicy.isHeld(company.getId())).isTrue();
        assertThat(notificationTypes(company.getId())).contains("COMPANY_PROOF_REFUSED");
        assertThat(companyProofs.submit(company.getFirebaseUid(), new CompanyProofRequest(NUMBER, null))
                .companyProofState()).isEqualTo(CompanyProofState.PENDING);
    }

    @Test
    void revoke_lifts_the_proof_hold() {
        UserEntity company = approvedCompany(null);
        assertThat(holdPolicy.isHeld(company.getId())).isTrue();

        gpProAdmin.revoke(company.getId(), adminId, "Activité professionnelle arrêtée");

        assertThat(holdPolicy.isHeld(company.getId())).isFalse();
    }

    @Test
    void resign_keeps_the_proof_hold_and_later_deliveries_stay_held() {
        UserEntity company = approvedCompany(null);
        assertThat(holdPolicy.isHeld(company.getId())).isTrue();

        gpProApplications.resign(company.getFirebaseUid());

        assertThat(holdPolicy.isHeld(company.getId())).isTrue();
        BidEntity bid = escrowedParcel(company, persistUser("cphr"));
        EscrowReleaseOutcome outcome = deliveryEventListener.releaseAfterLateEscrow(
                bid.getId(), bid.getSenderId(), company.getId(), "late-escrow");
        assertThat(outcome).isEqualTo(EscrowReleaseOutcome.PAYOUT_HELD);
        assertThat(paymentStatus(bid.getId())).isEqualTo("ESCROW");
    }

    @Test
    void deletion_request_then_reactivation_keeps_the_proof_hold_and_the_pending_proof() {
        UserEntity company = approvedCompany(null);
        companyProofs.submit(company.getFirebaseUid(), new CompanyProofRequest(NUMBER, null));
        UUID proofId = latestProofId(company.getId());

        userService.requestDeletion(company.getFirebaseUid());
        // Ce que publie GpProLifecycleListener#onAccountDeletionRequested (en différé) : rejoué ici pour un test
        // déterministe. C'est cet événement qui levait le gel avant la correction.
        tx.executeWithoutResult(s -> events.publishEvent(new GpProStatusChangedEvent(company.getId(), false)));
        userService.reactivateAccount(company.getFirebaseUid());

        UserEntity reactivated = userRepository.findById(company.getId()).orElseThrow();
        assertThat(companyPolicy.isCompany(reactivated)).isTrue();
        assertThat(holdPolicy.isHeld(company.getId())).isTrue();
        assertThat(holdPolicy.statusOf(company.getId()).reasons()).contains(PayoutHoldReason.COMPANY_PROOF_MISSING);
        // Le justificatif déposé survit à la demande de suppression.
        assertThat(proofDeletedAt(proofId)).isNull();
        assertThat(companyProofs.stateOf(reactivated)).isEqualTo(CompanyProofState.PENDING);
    }

    @Test
    void revoke_then_reapproval_of_another_identity_does_not_reuse_the_old_proof() {
        UserEntity company = approvedCompany(null);
        companyProofs.submit(company.getFirebaseUid(), new CompanyProofRequest(NUMBER, null));
        UUID accepted = latestProofId(company.getId());
        companyProofs.accept(accepted, adminId);
        assertThat(holdPolicy.isHeld(company.getId())).isFalse();

        gpProAdmin.revoke(company.getId(), adminId, "Activité professionnelle arrêtée");
        UserEntity again = approve(userRepository.findById(company.getId()).orElseThrow(),
                "Beta Logistique", "SN", null);

        assertThat(proofDeletedAt(accepted)).isNotNull();
        assertThat(companyPolicy.isCompany(again)).isTrue();
        assertThat(companyPolicy.hasProof(again)).isFalse();
        assertThat(holdPolicy.isHeld(again.getId())).isTrue();
        assertThat(companyProofs.stateOf(again)).isEqualTo(CompanyProofState.NONE);
    }

    @Test
    void resign_then_reapproval_of_another_identity_does_not_reuse_the_old_proof() {
        UserEntity company = approvedCompany(null);
        companyProofs.submit(company.getFirebaseUid(), new CompanyProofRequest(NUMBER, null));
        UUID accepted = latestProofId(company.getId());
        companyProofs.accept(accepted, adminId);

        gpProApplications.resign(company.getFirebaseUid());
        UserEntity again = approve(userRepository.findById(company.getId()).orElseThrow(),
                "Beta Logistique", "SN", null);

        assertThat(proofDeletedAt(accepted)).isNotNull();
        assertThat(companyPolicy.hasProof(again)).isFalse();
        assertThat(holdPolicy.isHeld(again.getId())).isTrue();
    }

    @Test
    void stale_pending_proof_is_purged_on_revoke_and_frees_a_new_submission() {
        UserEntity company = approvedCompany(null);
        companyProofs.submit(company.getFirebaseUid(), new CompanyProofRequest(NUMBER, null));
        UUID stale = latestProofId(company.getId());

        gpProAdmin.revoke(company.getId(), adminId, "Activité professionnelle arrêtée");

        assertThat(proofDeletedAt(stale)).isNotNull();
        assertThat(proofRepository.findById(stale)).isEmpty();
        UserEntity again = approve(userRepository.findById(company.getId()).orElseThrow(),
                "Beta Logistique", "SN", null);
        assertThat(companyProofs.submit(again.getFirebaseUid(), new CompanyProofRequest("SN-DKR-2025-B-7", null))
                .companyProofState()).isEqualTo(CompanyProofState.PENDING);
    }
}
