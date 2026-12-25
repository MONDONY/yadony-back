package com.yadony.api.requests.service;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.requests.dto.NegotiationAcceptRequest;
import com.yadony.api.requests.dto.NegotiationCounterRequest;
import com.yadony.api.requests.dto.NegotiationRejectRequest;
import com.yadony.api.requests.dto.NegotiationStartRequest;
import com.yadony.api.requests.entity.NegotiationMessageEntity;
import com.yadony.api.requests.entity.NegotiationMessageKind;
import com.yadony.api.requests.entity.NegotiationThreadEntity;
import com.yadony.api.requests.entity.NegotiationThreadStatus;
import com.yadony.api.requests.entity.PackageRequestEntity;
import com.yadony.api.requests.entity.PackageRequestStatus;
import com.yadony.api.requests.entity.ParcelSize;
import com.yadony.api.requests.repository.NegotiationMessageRepository;
import com.yadony.api.requests.repository.NegotiationThreadRepository;
import com.yadony.api.requests.repository.PackageRequestRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Compte dont la messagerie est coupée par un admin : le texte joint à une négociation de demande d'envoi est une
 * façon d'écrire à l'autre partie. Il est refusé avec une offre, une contre-offre ou une acceptation (le geste sans
 * texte passe), et retiré d'un refus, qui n'est jamais bloqué. La note d'un trajet dédié suit la même règle, vérifiée
 * sur PostgreSQL dans {@link NegotiationDedicatedTripBoatIT} (H2 ne connaît pas les verrous de sa création).
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("Négociation d'une demande d'envoi : compte coupé de messagerie")
class NegotiationMutedAccountIntegrationTest {

    private static final String WORDS = "Écrivez-moi ailleurs.";

    @Autowired private NegotiationService negotiationService;
    @Autowired private NegotiationThreadRepository threadRepository;
    @Autowired private NegotiationMessageRepository messageRepository;
    @Autowired private PackageRequestRepository packageRequestRepository;
    @Autowired private UserRepository userRepository;

    private UserEntity sender;
    private UserEntity traveler;
    private PackageRequestEntity request;

    @BeforeEach
    void setUp() {
        messageRepository.deleteAll();
        threadRepository.deleteAll();
        packageRequestRepository.deleteAll();
        userRepository.deleteAll();
        sender = persistUser("uid-mute-sender-" + UUID.randomUUID());
        traveler = persistUser("uid-mute-traveler-" + UUID.randomUUID());
        request = persistPackageRequest(sender.getId());
    }

    @Test
    @DisplayName("offre avec texte : 403 avant toute écriture ; sans texte, la garde laisse passer")
    void start() {
        mute(traveler);
        assertMuted(() -> negotiationService.start(traveler.getId(), offer(WORDS)));
        assertThat(threadRepository.findAll()).isEmpty();

        // Sans texte, le compte n'est plus arrêté par la sanction mais par la règle suivante (identité non vérifiée).
        for (String none : new String[]{null, "   "}) {
            assertThatThrownBy(() -> negotiationService.start(traveler.getId(), offer(none)))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("contact-kyc-required"));
        }
    }

    @Test
    @DisplayName("contre-offre avec texte : 403, rien d'écrit ; sans texte, elle part")
    void counter() {
        NegotiationThreadEntity thread = openThread();
        mute(sender);

        assertMuted(() -> negotiationService.counter(sender.getId(), thread.getId(), counterOffer(WORDS)));
        assertThat(messageRepository.findByThreadIdOrderByCreatedAtAsc(thread.getId())).hasSize(1);

        negotiationService.counter(sender.getId(), thread.getId(), counterOffer(null));
        assertThat(messageRepository.findByThreadIdOrderByCreatedAtAsc(thread.getId())).hasSize(2);
    }

    @Test
    @DisplayName("acceptation avec texte : 403, le fil reste ouvert ; sans texte, elle est conclue")
    void accept() {
        NegotiationThreadEntity thread = openThread();
        mute(sender);

        assertMuted(() -> negotiationService.accept(sender.getId(), thread.getId(),
                new NegotiationAcceptRequest(WORDS)));
        assertThat(status(thread)).isEqualTo(NegotiationThreadStatus.OPEN);

        negotiationService.accept(sender.getId(), thread.getId(), null);
        assertThat(status(thread)).isNotEqualTo(NegotiationThreadStatus.OPEN);
    }

    @Test
    @DisplayName("refus avec texte : jamais bloqué, le texte n'atteint pas l'autre partie")
    void reject() {
        NegotiationThreadEntity thread = openThread();
        mute(sender);

        negotiationService.reject(sender.getId(), thread.getId(), new NegotiationRejectRequest(WORDS));

        assertThat(status(thread)).isEqualTo(NegotiationThreadStatus.REJECTED);
        assertThat(lastMessage(thread).getKind()).isEqualTo(NegotiationMessageKind.REJECT);
        assertThat(lastMessage(thread).getBody()).isNull();
    }

    @Test
    @DisplayName("refus du trajet avec texte : jamais bloqué, aucun message écrit")
    void refuseTrip() {
        NegotiationThreadEntity thread = openThread();
        thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
        thread.setTravelerAnnouncementId(UUID.randomUUID());
        threadRepository.save(thread);
        mute(sender);

        negotiationService.refuseTrip(sender.getId(), thread.getId(), WORDS);

        assertThat(status(thread)).isEqualTo(NegotiationThreadStatus.AWAITING_TRIP);
        assertThat(messageRepository.findByThreadIdOrderByCreatedAtAsc(thread.getId()))
                .extracting(NegotiationMessageEntity::getBody).doesNotContain(WORDS);
    }

    @Test
    @DisplayName("sanction levée ou jamais posée : le texte passe comme avant")
    void notMuted_textTravels() {
        sender.setMessagingMutedUntil(Instant.now().minus(2, ChronoUnit.DAYS));
        userRepository.save(sender);
        NegotiationThreadEntity thread = openThread();

        negotiationService.reject(sender.getId(), thread.getId(), new NegotiationRejectRequest(WORDS));

        assertThat(lastMessage(thread).getBody()).isEqualTo(WORDS);
    }

    // ─── Fixtures ───────────────────────────────────────────────────────────────

    private static void assertMuted(ThrowingCallable gesture) {
        assertThatThrownBy(gesture).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(e.getErrorCode()).isEqualTo("messaging-muted");
        });
    }

    /** Deux jours, pas une heure : H2 relit cette date décalée du fuseau de la machine (TIMESTAMPTZ en vrai). */
    private void mute(UserEntity user) {
        user.setMessagingMutedUntil(Instant.now().plus(2, ChronoUnit.DAYS));
        userRepository.save(user);
    }

    private NegotiationThreadStatus status(NegotiationThreadEntity thread) {
        return threadRepository.findById(thread.getId()).orElseThrow().getStatus();
    }

    private NegotiationMessageEntity lastMessage(NegotiationThreadEntity thread) {
        List<NegotiationMessageEntity> all = messageRepository.findByThreadIdOrderByCreatedAtAsc(thread.getId());
        return all.get(all.size() - 1);
    }

    /** Fil ouvert par le voyageur : à l'expéditeur de répondre. */
    private NegotiationThreadEntity openThread() {
        NegotiationThreadEntity thread = persistThread(NegotiationThreadStatus.OPEN);
        messageRepository.save(NegotiationMessageEntity.create(thread.getId(), traveler.getId(),
                NegotiationMessageKind.PROPOSAL, new BigDecimal("35.00"), null));
        return thread;
    }

    private NegotiationStartRequest offer(String body) {
        return new NegotiationStartRequest(request.getId(), new BigDecimal("35.00"), LocalDate.now().plusDays(10),
                new BigDecimal("10.00"), null, body);
    }

    private static NegotiationCounterRequest counterOffer(String body) {
        return new NegotiationCounterRequest(new BigDecimal("30.00"), body);
    }

    private UserEntity persistUser(String firebaseUid) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(firebaseUid);
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.PENDING);
        Set<Role> roles = new HashSet<>();
        roles.add(Role.TRAVELER);
        roles.add(Role.SENDER);
        u.setRoles(roles);
        return userRepository.save(u);
    }

    private PackageRequestEntity persistPackageRequest(UUID senderId) {
        PackageRequestEntity e = new PackageRequestEntity();
        e.setSenderId(senderId);
        e.setDepartureCity("Paris");
        e.setArrivalCity("Dakar");
        e.setDesiredDate(LocalDate.now().plusDays(10));
        e.setDateToleranceDays((short) 2);
        e.setWeightKg(new BigDecimal("5.00"));
        e.setParcelSize(ParcelSize.SMALL);
        e.setTransportMode(TransportMode.PLANE);
        e.setContentCategory("vetements");
        e.setNegotiable(true);
        e.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE));
        e.setStatus(PackageRequestStatus.OPEN);
        return packageRequestRepository.save(e);
    }

    private NegotiationThreadEntity persistThread(NegotiationThreadStatus status) {
        NegotiationThreadEntity t = new NegotiationThreadEntity();
        t.setPackageRequestId(request.getId());
        t.setTravelerId(traveler.getId());
        t.setTravelerTravelDate(LocalDate.now().plusDays(10));
        t.setTravelerAvailableKg(new BigDecimal("10.00"));
        t.setStatus(status);
        t.setCurrentPriceEur(new BigDecimal("35.00"));
        t.setRoundsCount((short) 1);
        t.setLastActivityAt(LocalDateTime.now());
        return threadRepository.save(t);
    }
}
