package com.yadony.api.tracking.declaration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.tracking.declaration.dto.PendingConfirmationDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Liste « à confirmer » : un kind par écran, tri, filtres de sécurité, présignature de la photo. */
@ExtendWith(MockitoExtension.class)
class PendingConfirmationsServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final LocalDateTime NOW_UTC = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);

    @Mock HandoverDeclarationRepository declarations;
    @Mock BidRepository bidRepository;
    @Mock AnnouncementRepository announcementRepository;
    @Mock UserRepository userRepository;
    @Mock StorageService storageService;
    @Mock RecipientVisibilityPort recipientVisibility;
    @Mock PendingExternalQuestions externalQuestions;

    private final UUID meId = UUID.randomUUID();
    private final UUID otherId = UUID.randomUUID();
    private final UUID bidId = UUID.randomUUID();
    private final UUID annId = UUID.randomUUID();

    private PendingConfirmationsService service;
    private BidEntity bid;
    private AnnouncementEntity announcement;
    private UserEntity other;

    @BeforeEach
    void setUp() {
        service = newService(true);
        bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", bidId);
        bid.setAnnouncementId(annId);
        bid.setWeightKg(new BigDecimal("5.00"));
        bid.setContentCategory("Vêtements & tissus");
        bid.setTrackingNumber("DNY123456789");
        bid.setStatus(BidStatus.ACCEPTED);
        announcement = new AnnouncementEntity();
        ReflectionTestUtils.setField(announcement, "id", annId);
        announcement.setDepartureCity("Paris");
        announcement.setArrivalCity("Dakar");
        other = user(otherId, "Moussa", "Traoré");
        meIsSender(true);

        lenient().when(userRepository.findIdByFirebaseUid("uid-me")).thenReturn(Optional.of(meId));
        lenient().when(bidRepository.findAllById(any())).thenAnswer(inv -> List.of(bid));
        lenient().when(announcementRepository.findAllById(any())).thenAnswer(inv -> List.of(announcement));
        lenient().when(userRepository.findAllByIdIncludingDeleted(any())).thenAnswer(inv -> List.of(other));
    }

    private void meIsSender(boolean sender) {
        bid.setSenderId(sender ? meId : otherId);
        announcement.setTravelerId(sender ? otherId : meId);
    }

    // ── Un kind par écran ────────────────────────────────────────────────────

    @Test
    void askSenderHandover_isListedForTheSender_screen1() {
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED)));

        List<PendingConfirmationDto> list = service.listAndMarkSeen("uid-me");

        assertThat(list).singleElement().satisfies(dto -> {
            assertThat(dto.kind()).isEqualTo("ASK_SENDER_HANDOVER");
            assertThat(dto.bidId()).isEqualTo(bidId);
            assertThat(dto.announcementId()).isEqualTo(annId);
            assertThat(dto.tripLabel()).isEqualTo("Paris → Dakar");
            assertThat(dto.counterpartName()).isEqualTo("Moussa T.");
            assertThat(dto.counterpartInitials()).isEqualTo("MT");
            assertThat(dto.parcelSummary()).isEqualTo("Vêtements & tissus · 5 kg");
            assertThat(dto.trackingNumber()).isEqualTo("DNY123456789");
            assertThat(dto.declarationPhotoUrl()).isNull();
            assertThat(dto.snoozedUntil()).isNull();
        });
    }

    // ── Report « Pas encore » (snoozedUntil) ─────────────────────────────────

    @Test
    void askedQuestion_afterNotYet_staysListed_withSnoozedUntilTheNextReminder() {
        HandoverDeclarationEntity asked = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        asked.setRespondedAt(NOW_UTC.minusMinutes(10));
        asked.setNextReminderAt(NOW_UTC.plusMinutes(110));
        when(declarations.findPendingFor(meId)).thenReturn(List.of(asked));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.kind()).isEqualTo("ASK_SENDER_HANDOVER");
            assertThat(dto.snoozedUntil()).isEqualTo(NOW_UTC.plusMinutes(110));
        });
        // La consultation reste comptée : la validation d'office à 48 h ne change pas.
        verify(userRepository).markPendingConfirmationsSeen(meId, NOW_UTC);
    }

    @Test
    void askedDelivery_afterNotYet_isSnoozedForTheTravelerToo() {
        meIsSender(false);
        bid.setStatus(BidStatus.IN_TRANSIT);
        HandoverDeclarationEntity asked = declaration(DeclarationStage.DELIVERY, DeclarationStatus.ASKED);
        asked.setRespondedAt(NOW_UTC.minusMinutes(1));
        asked.setNextReminderAt(NOW_UTC.plusHours(2));
        when(declarations.findPendingFor(meId)).thenReturn(List.of(asked));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.kind()).isEqualTo("ASK_TRAVELER_DELIVERY");
            assertThat(dto.snoozedUntil()).isEqualTo(NOW_UTC.plusHours(2));
        });
    }

    @Test
    void askedQuestion_withoutNotYet_isNotSnoozed_evenWithAReminderPlanned() {
        // Relance partie, prochaine planifiée : la question attend sa réponse, la fenêtre doit s'ouvrir.
        HandoverDeclarationEntity asked = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        asked.setReminderCount(1);
        asked.setNextReminderAt(NOW_UTC.plusHours(2));
        when(declarations.findPendingFor(meId)).thenReturn(List.of(asked));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement()
                .extracting(PendingConfirmationDto::snoozedUntil).isNull();
    }

    @Test
    void snooze_endsWhenTheNextReminderIsDue_evenBeforeTheTaskRuns() {
        HandoverDeclarationEntity due = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        due.setRespondedAt(NOW_UTC.minusHours(2));
        due.setNextReminderAt(NOW_UTC);
        HandoverDeclarationEntity noReminder = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        noReminder.setRespondedAt(NOW_UTC.minusHours(1));
        noReminder.setNextReminderAt(null);
        when(declarations.findPendingFor(meId)).thenReturn(List.of(due, noReminder));

        assertThat(service.listAndMarkSeen("uid-me")).hasSize(2)
                .allSatisfy(dto -> assertThat(dto.snoozedUntil()).isNull());
    }

    @Test
    void snoozedUntil_onlyForAskedQuestions() {
        // Une déclaration répondue (démenti) a un respondedAt : ce n'est pas un report.
        for (DeclarationStatus status : DeclarationStatus.values()) {
            HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, status);
            d.setRespondedAt(NOW_UTC.minusMinutes(5));
            d.setNextReminderAt(NOW_UTC.plusHours(1));
            assertThat(PendingConfirmationsService.snoozedUntil(d, NOW_UTC)).as("statut %s", status)
                    .isEqualTo(status == DeclarationStatus.ASKED ? NOW_UTC.plusHours(1) : null);
        }
    }

    @Test
    void confirmHandover_isListedForTheTraveler_screen2_notForTheSender() {
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.PENDING);
        when(declarations.findPendingFor(meId)).thenReturn(List.of(d));
        // Voyageur : l'écran 2.
        meIsSender(false);
        other = user(otherId, "Awa", "Diallo");
        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.kind()).isEqualTo("CONFIRM_HANDOVER");
            assertThat(dto.counterpartName()).isEqualTo("Awa D.");
            assertThat(dto.declaredAt()).isEqualTo(d.getDeclaredAt());
        });
        // Expéditeur : il attend, rien à afficher.
        meIsSender(true);
        assertThat(service.listAndMarkSeen("uid-me")).isEmpty();
    }

    @Test
    void handoverDenied_isANoticeForTheSender_screen5_untilAcknowledged() {
        meIsSender(true);
        HandoverDeclarationEntity denied = declaration(DeclarationStage.HANDOVER, DeclarationStatus.DENIED);
        HandoverDeclarationEntity contested = declaration(DeclarationStage.HANDOVER, DeclarationStatus.CONTESTED);
        contested.setDisputeType(DisputeTypes.HANDOVER_DENIED);
        HandoverDeclarationEntity acknowledged = declaration(DeclarationStage.HANDOVER, DeclarationStatus.DENIED);
        acknowledged.setNoticeAcknowledgedAt(NOW_UTC.minusHours(1));
        when(declarations.findPendingFor(meId)).thenReturn(List.of(denied, contested, acknowledged));

        List<PendingConfirmationDto> list = service.listAndMarkSeen("uid-me");

        assertThat(list).extracting(PendingConfirmationDto::kind)
                .containsExactly("HANDOVER_DENIED_NOTICE", "HANDOVER_DENIED_NOTICE");
        assertThat(list).extracting(PendingConfirmationDto::declarationId)
                .containsExactlyInAnyOrder(denied.getId(), contested.getId());
    }

    /**
     * Revue finale, Important 1 : une remise escaladée faute de confirmation (litige {@code HANDOVER_UNCONFIRMED})
     * n'a été démentie par personne. L'expéditeur ne doit pas voir l'écran 5 « X dit ne pas avoir reçu », dont le
     * lien « Je me suis trompé » renverrait 409 (le retrait attend une déclaration DENIED).
     */
    @Test
    void handoverUnconfirmedEscalation_isNeverADeniedNotice() {
        meIsSender(true);
        HandoverDeclarationEntity escalated = declaration(DeclarationStage.HANDOVER, DeclarationStatus.CONTESTED);
        escalated.setDisputeType(DisputeTypes.HANDOVER_UNCONFIRMED);
        HandoverDeclarationEntity deniedContested = declaration(DeclarationStage.HANDOVER, DeclarationStatus.CONTESTED);
        deniedContested.setDisputeType(DisputeTypes.HANDOVER_DENIED);
        when(declarations.findPendingFor(meId)).thenReturn(List.of(escalated, deniedContested));

        assertThat(service.listAndMarkSeen("uid-me")).extracting(PendingConfirmationDto::declarationId)
                .containsExactly(deniedContested.getId());
        assertThat(PendingConfirmationsService.kindOf(escalated, true)).isEmpty();
    }

    @Test
    void handoverDenied_isNotListedForTheTraveler() {
        meIsSender(false);
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.DENIED)));

        assertThat(service.listAndMarkSeen("uid-me")).isEmpty();
    }

    @Test
    void askTravelerDelivery_isListedForTheTraveler_screen6() {
        meIsSender(false);
        bid.setStatus(BidStatus.IN_TRANSIT);
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.DELIVERY, DeclarationStatus.ASKED)));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement()
                .extracting(PendingConfirmationDto::kind).isEqualTo("ASK_TRAVELER_DELIVERY");
    }

    @Test
    void confirmDelivery_isListedForTheSender_screen7_withAutoConfirmAndPresignedPhoto() {
        bid.setStatus(BidStatus.HANDED_OVER);
        HandoverDeclarationEntity d = declaration(DeclarationStage.DELIVERY, DeclarationStatus.PENDING);
        d.setAutoConfirmAt(NOW_UTC.plusHours(48));
        d.setDeclarationPhotoKey("tracking/" + bidId + "/photo.jpg");
        when(declarations.findPendingFor(meId)).thenReturn(List.of(d));
        when(storageService.generatePresignedUrl("tracking/" + bidId + "/photo.jpg", Duration.ofMinutes(15)))
                .thenReturn("https://r2.example/signed");

        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.kind()).isEqualTo("CONFIRM_DELIVERY");
            assertThat(dto.autoConfirmAt()).isEqualTo(NOW_UTC.plusHours(48));
            assertThat(dto.declarationPhotoUrl()).isEqualTo("https://r2.example/signed");
        });
    }

    @Test
    void deliveryDenied_isListedForTheTraveler_screen8() {
        meIsSender(false);
        bid.setStatus(BidStatus.ARRIVED);
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.DELIVERY, DeclarationStatus.DENIED)));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement()
                .extracting(PendingConfirmationDto::kind).isEqualTo("DELIVERY_DENIED");
    }

    @Test
    void everyOtherCombination_isNotListed() {
        for (DeclarationStatus status : DeclarationStatus.values()) {
            for (boolean sender : new boolean[]{true, false}) {
                HandoverDeclarationEntity handover = declaration(DeclarationStage.HANDOVER, status);
                HandoverDeclarationEntity delivery = declaration(DeclarationStage.DELIVERY, status);
                // Sans type de litige, une remise CONTESTED n'est pas un démenti : jamais listée (voir
                // handoverUnconfirmedEscalation_isNeverADeniedNotice).
                boolean handoverListed = sender
                        ? status == DeclarationStatus.ASKED || status == DeclarationStatus.DENIED
                        : status == DeclarationStatus.PENDING;
                boolean deliveryListed = sender ? status == DeclarationStatus.PENDING
                        : status == DeclarationStatus.ASKED || status == DeclarationStatus.DENIED;
                assertThat(PendingConfirmationsService.kindOf(handover, sender).isPresent())
                        .as("remise %s expéditeur=%s", status, sender).isEqualTo(handoverListed);
                assertThat(PendingConfirmationsService.kindOf(delivery, sender).isPresent())
                        .as("livraison %s expéditeur=%s", status, sender).isEqualTo(deliveryListed);
            }
        }
    }

    @Test
    void supersededNotListed() {
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.SUPERSEDED),
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.WITHDRAWN),
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.CONFIRMED)));

        assertThat(service.listAndMarkSeen("uid-me")).isEmpty();
    }

    @Test
    void sortedByDeclaredAt() {
        meIsSender(false);
        HandoverDeclarationEntity late = declaration(DeclarationStage.HANDOVER, DeclarationStatus.PENDING);
        late.setDeclaredAt(NOW_UTC.minusHours(1));
        HandoverDeclarationEntity early = declaration(DeclarationStage.HANDOVER, DeclarationStatus.PENDING);
        early.setDeclaredAt(NOW_UTC.minusHours(5));
        HandoverDeclarationEntity middle = declaration(DeclarationStage.HANDOVER, DeclarationStatus.PENDING);
        middle.setDeclaredAt(NOW_UTC.minusHours(3));
        when(declarations.findPendingFor(meId)).thenReturn(List.of(late, early, middle));

        assertThat(service.listAndMarkSeen("uid-me")).extracting(PendingConfirmationDto::declarationId)
                .containsExactly(early.getId(), middle.getId(), late.getId());
    }

    @Test
    void askedQuestion_withoutDeclaredAt_sortsByCreationDate() {
        HandoverDeclarationEntity asked = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        asked.setDeclaredAt(null);
        ReflectionTestUtils.setField(asked, "createdAt", NOW_UTC.minusHours(4));
        HandoverDeclarationEntity denied = declaration(DeclarationStage.HANDOVER, DeclarationStatus.DENIED);
        denied.setDeclaredAt(NOW_UTC.minusHours(2));
        HandoverDeclarationEntity undated = declaration(DeclarationStage.HANDOVER, DeclarationStatus.DENIED);
        undated.setDeclaredAt(null);
        when(declarations.findPendingFor(meId)).thenReturn(List.of(denied, undated, asked));

        assertThat(service.listAndMarkSeen("uid-me")).extracting(PendingConfirmationDto::declarationId)
                .containsExactly(asked.getId(), denied.getId(), undated.getId());
    }

    // ── Filtres de sécurité ──────────────────────────────────────────────────

    @Test
    void parcelNoLongerActionable_isNotListed() {
        bid.setStatus(BidStatus.CANCELLED);
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED),
                declaration(DeclarationStage.DELIVERY, DeclarationStatus.PENDING)));
        assertThat(service.listAndMarkSeen("uid-me")).isEmpty();

        // Livraison : un colis déjà livré par le code ne propose plus rien ; remise : un colis déjà remis non plus.
        bid.setStatus(BidStatus.COMPLETED);
        assertThat(service.listAndMarkSeen("uid-me")).isEmpty();
        bid.setStatus(BidStatus.HANDED_OVER);
        assertThat(service.listAndMarkSeen("uid-me")).singleElement()
                .extracting(PendingConfirmationDto::kind).isEqualTo("CONFIRM_DELIVERY");
    }

    @Test
    void missingBidOrAnnouncement_isSkipped() {
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED)));
        when(bidRepository.findAllById(any())).thenReturn(List.of());
        assertThat(service.listAndMarkSeen("uid-me")).isEmpty();

        when(bidRepository.findAllById(any())).thenAnswer(inv -> List.of(bid));
        when(announcementRepository.findAllById(any())).thenReturn(List.of());
        assertThat(service.listAndMarkSeen("uid-me")).isEmpty();
    }

    // ── Consultation et interrupteur ─────────────────────────────────────────

    @Test
    void listing_marksTheListAsSeen_evenWhenEmpty() {
        when(declarations.findPendingFor(meId)).thenReturn(List.of());

        assertThat(service.listAndMarkSeen("uid-me")).isEmpty();

        verify(userRepository).markPendingConfirmationsSeen(meId, NOW_UTC);
        verifyNoInteractions(bidRepository, announcementRepository, recipientVisibility);
    }

    @Test
    void flagOff_is404FeatureDisabled_andNothingIsMarked() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> newService(false).listAndMarkSeen("uid-me"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ex.getErrorCode()).isEqualTo("feature-disabled");
        verify(userRepository, never()).markPendingConfirmationsSeen(any(), any());
    }

    // ── Colis hors Yadony : « Avez-vous livré ? » ────────────────────────────

    @Test
    void externalQuestion_isListedWithItsOwnKind_andNoDeclarationNorBid() {
        externalOn();
        UUID parcelId = UUID.randomUUID();
        announcement.setArrivalCity("Dakar");
        announcement.setDeliveryAddressLabel("Dakar Centre");
        announcement.setArrivalDate(LocalDate.of(2026, 11, 29));
        when(declarations.findPendingFor(meId)).thenReturn(List.of());
        when(externalQuestions.pendingFor(meId, NOW_UTC)).thenReturn(List.of(question(parcelId, NOW_UTC.minusHours(3))));

        List<PendingConfirmationDto> list = service.listAndMarkSeen("uid-me");

        assertThat(list).singleElement().satisfies(dto -> {
            assertThat(dto.kind()).isEqualTo("ASK_EXTERNAL_DELIVERY");
            assertThat(dto.externalParcelId()).isEqualTo(parcelId);
            assertThat(dto.declarationId()).isNull();
            assertThat(dto.bidId()).isNull();
            assertThat(dto.announcementId()).isEqualTo(annId);
            assertThat(dto.tripLabel()).isEqualTo("Paris → Dakar");
            assertThat(dto.counterpartName()).isEqualTo("Awa D.");
            assertThat(dto.counterpartInitials()).isEqualTo("AD");
            assertThat(dto.recipientName()).isEqualTo("Moussa T.");
            assertThat(dto.parcelSummary()).isEqualTo("Vêtements & tissus · 2 kg");
            assertThat(dto.trackingNumber()).isEqualTo("DNY999999999");
            assertThat(dto.arrivalCity()).isEqualTo("Dakar");
            assertThat(dto.arrivalDate()).isEqualTo(LocalDate.of(2026, 11, 29));
            assertThat(dto.deliveryPlace()).isEqualTo("Dakar Centre");
            assertThat(dto.declaredAt()).isNull();
            assertThat(dto.paymentMethod()).isNull();
        });
    }

    /**
     * Pool de connexions : la lecture des questions hors Yadony se fait APRÈS la transaction des déclarations, jamais
     * pendant. Avant, elle s'ouvrait en {@code REQUIRES_NEW} dans la transaction de la liste : chaque appel tenait deux
     * connexions à la fois, et 20 appels simultanés (taille du pool) s'attendaient les uns les autres jusqu'au délai
     * d'Hikari.
     */
    @Test
    void externalQuestions_areReadAfterTheDeclarationsTransaction_neverInsideIt() {
        externalOn();
        org.springframework.transaction.PlatformTransactionManager txManager =
                org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class);
        org.springframework.transaction.TransactionStatus status =
                new org.springframework.transaction.support.SimpleTransactionStatus();
        when(txManager.getTransaction(any())).thenReturn(status);
        service.setTransactionManager(txManager);
        when(declarations.findPendingFor(meId)).thenReturn(List.of());
        when(externalQuestions.pendingFor(meId, NOW_UTC)).thenReturn(List.of(question(UUID.randomUUID(), NOW_UTC)));

        assertThat(service.listAndMarkSeen("uid-me")).hasSize(1);

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(txManager, userRepository, declarations,
                externalQuestions);
        order.verify(txManager).getTransaction(any());
        order.verify(userRepository).markPendingConfirmationsSeen(meId, NOW_UTC);
        order.verify(declarations).findPendingFor(meId);
        order.verify(txManager).commit(status);
        order.verify(externalQuestions).pendingFor(meId, NOW_UTC);
    }

    @Test
    void externalQuestion_withoutNames_fallsBackToUnknown() {
        externalOn();
        when(declarations.findPendingFor(meId)).thenReturn(List.of());
        when(externalQuestions.pendingFor(meId, NOW_UTC)).thenReturn(List.of(new PendingExternalQuestions.Question(
                UUID.randomUUID(), annId, "DNY1", null, null, null, null, NOW_UTC.minusHours(1))));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.counterpartName()).isEqualTo(UserEntity.UNKNOWN_DISPLAY_NAME);
            assertThat(dto.counterpartInitials()).isEqualTo("?");
            assertThat(dto.recipientName()).isNull();
            assertThat(dto.parcelSummary()).isEmpty();
        });
    }

    @Test
    void externalQuestion_ofATripThatNoLongerExists_isDropped() {
        externalOn();
        when(declarations.findPendingFor(meId)).thenReturn(List.of());
        when(announcementRepository.findAllById(any())).thenAnswer(inv -> List.of());
        when(externalQuestions.pendingFor(meId, NOW_UTC)).thenReturn(List.of(question(UUID.randomUUID(), NOW_UTC)));

        assertThat(service.listAndMarkSeen("uid-me")).isEmpty();
    }

    @Test
    void externalQuestions_areSortedWithTheDeclarations_oldestFirst() {
        externalOn();
        // Déclaration faite il y a 2 h ; questions échues il y a 5 h et 1 h : la plus ancienne passe devant.
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED)));
        UUID older = UUID.randomUUID();
        UUID newer = UUID.randomUUID();
        when(externalQuestions.pendingFor(meId, NOW_UTC)).thenReturn(List.of(
                question(older, NOW_UTC.minusHours(5)), question(newer, NOW_UTC.minusHours(1))));

        List<PendingConfirmationDto> list = service.listAndMarkSeen("uid-me");

        assertThat(list).extracting(PendingConfirmationDto::kind)
                .containsExactly("ASK_EXTERNAL_DELIVERY", "ASK_SENDER_HANDOVER", "ASK_EXTERNAL_DELIVERY");
        assertThat(list.get(0).externalParcelId()).isEqualTo(older);
        assertThat(list.get(2).externalParcelId()).isEqualTo(newer);
    }

    @Test
    void declarationsOff_externalOn_servesOnlyTheExternalQuestions_andMarksNothingSeen() {
        externalOn();
        UUID parcelId = UUID.randomUUID();
        when(externalQuestions.pendingFor(meId, NOW_UTC)).thenReturn(List.of(question(parcelId, NOW_UTC)));

        List<PendingConfirmationDto> list = newService(false).listAndMarkSeen("uid-me");

        assertThat(list).singleElement().extracting(PendingConfirmationDto::externalParcelId).isEqualTo(parcelId);
        // La lecture ne vaut pas consultation des déclarations : la validation d'office ne s'y appuie pas.
        verify(userRepository, never()).markPendingConfirmationsSeen(any(), any());
        verifyNoInteractions(declarations);
    }

    @Test
    void declarationsOn_externalOff_neverAsksTheExternalPort() {
        when(declarations.findPendingFor(meId)).thenReturn(List.of());

        assertThat(service.listAndMarkSeen("uid-me")).isEmpty();

        verify(externalQuestions, never()).pendingFor(any(), any());
    }

    @Test
    void externalQuestionsFailing_neverBreakTheDeclarations_andIsLoggedAtError() {
        externalOn();
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED)));
        when(externalQuestions.pendingFor(meId, NOW_UTC)).thenThrow(new IllegalStateException("panne externe"));
        Logger serviceLogger = (Logger) LoggerFactory.getLogger(PendingConfirmationsService.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        serviceLogger.addAppender(logs);
        try {
            List<PendingConfirmationDto> list = service.listAndMarkSeen("uid-me");

            // La fenêtre bloquante des déclarations est servie telle quelle, la consultation reste comptée.
            assertThat(list).singleElement().extracting(PendingConfirmationDto::kind).isEqualTo("ASK_SENDER_HANDOVER");
            verify(userRepository).markPendingConfirmationsSeen(meId, NOW_UTC);
            assertThat(logs.list).anySatisfy(e -> {
                assertThat(e.getLevel()).isEqualTo(Level.ERROR);
                assertThat(e.getFormattedMessage()).contains("colis hors Yadony").contains(meId.toString());
            });
        } finally {
            serviceLogger.detachAppender(logs);
        }
    }

    @Test
    void externalQuestionsFailing_withDeclarationsOff_returnsAnEmptyList() {
        externalOn();
        when(externalQuestions.pendingFor(meId, NOW_UTC)).thenThrow(new IllegalStateException("panne externe"));

        assertThat(newService(false).listAndMarkSeen("uid-me")).isEmpty();
    }

    private void externalOn() {
        when(externalQuestions.enabled()).thenReturn(true);
    }

    private PendingExternalQuestions.Question question(UUID parcelId, LocalDateTime dueAt) {
        return new PendingExternalQuestions.Question(parcelId, annId, "DNY999999999", "Awa Diallo", "Moussa Traore",
                "Vêtements & tissus", new BigDecimal("2.00"), dueAt);
    }

    @Test
    void unknownUser_is401() {
        when(userRepository.findIdByFirebaseUid("uid-ghost")).thenReturn(Optional.empty());

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.listAndMarkSeen("uid-ghost"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(userRepository, never()).markPendingConfirmationsSeen(any(), any());
    }

    // ── Détails du rendu ─────────────────────────────────────────────────────

    @Test
    void photo_unusableKeyOrBlank_givesNoUrl_andNeverTheKey() {
        HandoverDeclarationEntity broken = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        broken.setDeclarationPhotoKey("../secret");
        HandoverDeclarationEntity blank = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        blank.setDeclarationPhotoKey(" ");
        when(declarations.findPendingFor(meId)).thenReturn(List.of(broken, blank));
        when(storageService.generatePresignedUrl(anyString(), any())).thenThrow(new IllegalArgumentException("traversal"));

        List<PendingConfirmationDto> list = service.listAndMarkSeen("uid-me");

        assertThat(list).hasSize(2).allSatisfy(dto -> assertThat(dto.declarationPhotoUrl()).isNull());
        verify(storageService).generatePresignedUrl("../secret", PendingConfirmationsService.PHOTO_URL_EXPIRY);
        verify(storageService, never()).generatePresignedUrl(" ", PendingConfirmationsService.PHOTO_URL_EXPIRY);
    }

    @Test
    void counterpartMissing_showsUnknownName() {
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED)));
        when(userRepository.findAllByIdIncludingDeleted(any())).thenReturn(List.of());

        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.counterpartName()).isEqualTo("Utilisateur");
            assertThat(dto.counterpartInitials()).isEqualTo("?");
        });
    }

    @Test
    void initials_fallBackToTheFirstLetterOfTheDisplayName() {
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED)));

        other = user(otherId, "aminata", null);
        assertThat(service.listAndMarkSeen("uid-me")).singleElement()
                .extracting(PendingConfirmationDto::counterpartInitials).isEqualTo("A");

        other = user(otherId, null, null);
        other.setUsername("seydou_92");
        assertThat(service.listAndMarkSeen("uid-me")).singleElement()
                .extracting(PendingConfirmationDto::counterpartInitials).isEqualTo("S");

        other = user(otherId, null, null);
        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.counterpartInitials()).isEqualTo("?");
            assertThat(dto.counterpartName()).isEqualTo("Utilisateur");
        });
    }

    @Test
    void parcelSummary_variants() {
        bid.setContentCategory("Vêtements & tissus,Autre");
        bid.setWeightKg(new BigDecimal("2.50"));
        assertThat(PendingConfirmationsService.parcelSummary(bid)).isEqualTo("Vêtements & tissus, Autre · 2.5 kg");

        bid.setContentCategory(null);
        assertThat(PendingConfirmationsService.parcelSummary(bid)).isEqualTo("2.5 kg");

        bid.setContentCategory("Documents & administratif");
        bid.setWeightKg(null);
        assertThat(PendingConfirmationsService.parcelSummary(bid)).isEqualTo("Documents & administratif");

        bid.setContentCategory(null);
        assertThat(PendingConfirmationsService.parcelSummary(bid)).isEmpty();
    }

    // ── Champs d'écran : ce que chaque écran affiche, et rien d'autre ────────

    @Test
    void askSenderHandover_carriesOnlyTheDropOffDeadline_screen1() {
        fillScreenSources();
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED)));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.handoverDeadline()).isEqualTo(NOW_UTC.plusHours(8));
            assertNoScreenFieldBut(dto, "handoverDeadline");
        });
        verifyNoInteractions(recipientVisibility);
        verify(storageService, never()).avatarUrl(any());
    }

    @Test
    void confirmHandover_carriesWeightContentAndSenderAvatar_screens2_2a_3b() {
        meIsSender(false);
        fillScreenSources();
        when(storageService.avatarUrl("avatars/" + otherId + ".jpg")).thenReturn("https://r2.example/avatar");
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.PENDING)));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.kind()).isEqualTo("CONFIRM_HANDOVER");
            assertThat(dto.weightKg()).isEqualByComparingTo("5");
            assertThat(dto.contentCategory()).isEqualTo("Vêtements & tissus");
            assertThat(dto.counterpartAvatarUrl()).isEqualTo("https://r2.example/avatar");
            assertNoScreenFieldBut(dto, "weightKg", "contentCategory", "counterpartAvatarUrl");
        });
        verifyNoInteractions(recipientVisibility);
    }

    @Test
    void handoverDeniedNotice_carriesNoScreenField_screen5() {
        fillScreenSources();
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.DENIED)));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.kind()).isEqualTo("HANDOVER_DENIED_NOTICE");
            assertNoScreenFieldBut(dto);
        });
    }

    @Test
    void askTravelerDelivery_carriesArrivalRecipientAndPlace_screen6() {
        meIsSender(false);
        bid.setStatus(BidStatus.IN_TRANSIT);
        fillScreenSources();
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.DELIVERY, DeclarationStatus.ASKED)));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.kind()).isEqualTo("ASK_TRAVELER_DELIVERY");
            assertThat(dto.arrivalCity()).isEqualTo("Dakar");
            assertThat(dto.arrivalDate()).isEqualTo(LocalDate.of(2026, 11, 30));
            assertThat(dto.recipientName()).isEqualTo("Kadi T.");
            assertThat(dto.deliveryPlace()).isEqualTo("Cocody, Abidjan");
            assertNoScreenFieldBut(dto, "arrivalCity", "arrivalDate", "recipientName", "deliveryPlace");
        });
        verify(recipientVisibility).hiddenFromTraveler(Set.of(bidId));
        verify(storageService, never()).avatarUrl(any());
    }

    @Test
    void confirmDelivery_carriesRecipientAndPlace_screen7() {
        bid.setStatus(BidStatus.ARRIVED);
        fillScreenSources();
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.DELIVERY, DeclarationStatus.PENDING)));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.kind()).isEqualTo("CONFIRM_DELIVERY");
            assertThat(dto.recipientName()).isEqualTo("Kadi T.");
            assertThat(dto.deliveryPlace()).isEqualTo("Cocody, Abidjan");
            assertNoScreenFieldBut(dto, "recipientName", "deliveryPlace");
        });
        // L'expéditeur voit toujours son destinataire : la règle du voyageur n'est pas lue.
        verifyNoInteractions(recipientVisibility);
    }

    @Test
    void deliveryDenied_carriesOnlyTheRecipient_screen8() {
        meIsSender(false);
        bid.setStatus(BidStatus.ARRIVED);
        fillScreenSources();
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.DELIVERY, DeclarationStatus.DENIED)));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.kind()).isEqualTo("DELIVERY_DENIED");
            assertThat(dto.recipientName()).isEqualTo("Kadi T.");
            assertNoScreenFieldBut(dto, "recipientName");
        });
    }

    @Test
    void recipientWhoDeclined_isHiddenFromTheTraveler_neverFromTheSender() {
        fillScreenSources();
        HandoverDeclarationEntity delivery = declaration(DeclarationStage.DELIVERY, DeclarationStatus.ASKED);
        when(declarations.findPendingFor(meId)).thenReturn(List.of(delivery));
        when(recipientVisibility.hiddenFromTraveler(Set.of(bidId))).thenReturn(Set.of(bidId));

        // Voyageur, écran 6 : le destinataire s'est retiré, son nom ne sort plus ; le reste de l'écran demeure.
        meIsSender(false);
        bid.setStatus(BidStatus.IN_TRANSIT);
        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.recipientName()).isNull();
            assertThat(dto.deliveryPlace()).isEqualTo("Cocody, Abidjan");
        });
        // Écran 8 : même règle.
        delivery.setStatus(DeclarationStatus.DENIED);
        assertThat(service.listAndMarkSeen("uid-me")).singleElement()
                .extracting(PendingConfirmationDto::recipientName).isNull();

        // Expéditeur, écran 7 : il a saisi ce nom, il le voit toujours (fiche du colis identique).
        meIsSender(true);
        delivery.setStatus(DeclarationStatus.PENDING);
        assertThat(service.listAndMarkSeen("uid-me")).singleElement()
                .extracting(PendingConfirmationDto::recipientName).isEqualTo("Kadi T.");
        verify(recipientVisibility, org.mockito.Mockito.times(2)).hiddenFromTraveler(Set.of(bidId));
    }

    @Test
    void missingValues_areLeftOut_neverBlank() {
        meIsSender(false);
        bid.setHandoverDeadline(null);
        bid.setWeightKg(null);
        bid.setContentCategory(" ");
        bid.setRecipientName("06 12 34 56 78");
        announcement.setDeliveryAddressLabel(" ");
        announcement.setArrivalCity("Dakar");
        announcement.setDepartureDate(LocalDate.of(2026, 11, 28));
        other.setAvatarUrl(null);
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.PENDING)));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.weightKg()).isNull();
            assertThat(dto.contentCategory()).isNull();
            assertThat(dto.counterpartAvatarUrl()).isNull();
        });

        bid.setStatus(BidStatus.IN_TRANSIT);
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.DELIVERY, DeclarationStatus.ASKED)));
        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            // Un numéro tapé dans le champ du nom ne sort jamais, même en partie.
            assertThat(dto.recipientName()).isNull();
            assertThat(dto.deliveryPlace()).isNull();
            // Sans date d'arrivée : le jour du départ, comme la question « Avez-vous livré ? ».
            assertThat(dto.arrivalDate()).isEqualTo(LocalDate.of(2026, 11, 28));
        });

        meIsSender(true);
        bid.setStatus(BidStatus.ACCEPTED);
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED)));
        assertThat(service.listAndMarkSeen("uid-me")).singleElement()
                .extracting(PendingConfirmationDto::handoverDeadline).isNull();
    }

    /**
     * Recette du 01/12 (D-4) : l'app adapte ses textes au mode de paiement (en espèces, pas de « paiement versé »). Servi
     * à chaque {@code kind}, valeur de la fiche du colis ; absent quand le colis n'en a pas.
     */
    @Test
    void paymentMethod_isServedOnEveryKind_andLeftOutWhenUnknown() {
        bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
        Object[][] cases = {
                {true, DeclarationStage.HANDOVER, DeclarationStatus.ASKED, BidStatus.ACCEPTED, "ASK_SENDER_HANDOVER"},
                {false, DeclarationStage.HANDOVER, DeclarationStatus.PENDING, BidStatus.ACCEPTED, "CONFIRM_HANDOVER"},
                {true, DeclarationStage.HANDOVER, DeclarationStatus.DENIED, BidStatus.ACCEPTED,
                        "HANDOVER_DENIED_NOTICE"},
                {false, DeclarationStage.DELIVERY, DeclarationStatus.ASKED, BidStatus.IN_TRANSIT,
                        "ASK_TRAVELER_DELIVERY"},
                {true, DeclarationStage.DELIVERY, DeclarationStatus.PENDING, BidStatus.ARRIVED, "CONFIRM_DELIVERY"},
                {false, DeclarationStage.DELIVERY, DeclarationStatus.DENIED, BidStatus.ARRIVED, "DELIVERY_DENIED"}};
        for (Object[] c : cases) {
            meIsSender((Boolean) c[0]);
            bid.setStatus((BidStatus) c[3]);
            when(declarations.findPendingFor(meId)).thenReturn(List.of(
                    declaration((DeclarationStage) c[1], (DeclarationStatus) c[2])));
            assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
                assertThat(dto.kind()).isEqualTo(c[4]);
                assertThat(dto.paymentMethod()).as((String) c[4]).isEqualTo("CASH");
            });
        }

        bid.setPaymentMethod(null);
        assertThat(service.listAndMarkSeen("uid-me")).singleElement()
                .extracting(PendingConfirmationDto::paymentMethod).isNull();
    }

    @Test
    void avatar_ofADeletedAccountOrUnsignable_isLeftOut_andTheListStillAnswers() {
        meIsSender(false);
        fillScreenSources();
        when(declarations.findPendingFor(meId)).thenReturn(List.of(
                declaration(DeclarationStage.HANDOVER, DeclarationStatus.PENDING)));
        when(storageService.avatarUrl(anyString())).thenThrow(new IllegalStateException("R2 indisponible"));

        assertThat(service.listAndMarkSeen("uid-me")).singleElement().satisfies(dto -> {
            assertThat(dto.counterpartAvatarUrl()).isNull();
            assertThat(dto.weightKg()).isEqualByComparingTo("5");
        });

        ReflectionTestUtils.setField(other, "deletedAt", NOW_UTC.minusDays(1));
        org.mockito.Mockito.clearInvocations(storageService);
        assertThat(service.listAndMarkSeen("uid-me")).singleElement()
                .extracting(PendingConfirmationDto::counterpartAvatarUrl).isNull();
        verify(storageService, never()).avatarUrl(any());
    }

    @Test
    void severalParcels_oneBatchReadPerEntityType_neverOnePerLine() {
        // Voyageur de trois colis de trois expéditeurs : deux remises à confirmer (écran 2), une livraison
        // à déclarer (écran 6), une livraison démentie (écran 8).
        meIsSender(false);
        fillScreenSources();
        UUID sender2 = UUID.randomUUID();
        UUID sender3 = UUID.randomUUID();
        BidEntity bid2 = otherBid(sender2, BidStatus.ACCEPTED, "Ibrahim Koné", "1.00");
        BidEntity bid3 = otherBid(sender3, BidStatus.ARRIVED, "Mariam Diop", "3.00");
        BidEntity bid4 = otherBid(sender2, BidStatus.IN_TRANSIT, "Aïssata Ba", "2.00");
        bid2.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
        bid3.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);
        UserEntity ibrahim = user(sender2, "Ibrahim", "Koné");
        UserEntity fatou = user(sender3, "Fatou", "Sow");
        when(bidRepository.findAllById(any())).thenAnswer(inv -> List.of(bid, bid2, bid3, bid4));
        when(userRepository.findAllByIdIncludingDeleted(any())).thenAnswer(inv -> List.of(other, ibrahim, fatou));
        when(recipientVisibility.hiddenFromTraveler(any())).thenReturn(Set.of(bid4.getId()));
        HandoverDeclarationEntity d1 = declaration(DeclarationStage.HANDOVER, DeclarationStatus.PENDING);
        HandoverDeclarationEntity d2 = declarationOf(bid2, DeclarationStage.HANDOVER, DeclarationStatus.PENDING, 3);
        HandoverDeclarationEntity d3 = declarationOf(bid3, DeclarationStage.DELIVERY, DeclarationStatus.DENIED, 1);
        HandoverDeclarationEntity d4 = declarationOf(bid4, DeclarationStage.DELIVERY, DeclarationStatus.ASKED, 4);
        when(declarations.findPendingFor(meId)).thenReturn(List.of(d1, d2, d3, d4));

        List<PendingConfirmationDto> list = service.listAndMarkSeen("uid-me");

        assertThat(list).extracting(PendingConfirmationDto::kind).containsExactly(
                "ASK_TRAVELER_DELIVERY", "CONFIRM_HANDOVER", "CONFIRM_HANDOVER", "DELIVERY_DENIED");
        assertThat(list).extracting(PendingConfirmationDto::counterpartName)
                .containsExactly("Ibrahim K.", "Ibrahim K.", "Moussa T.", "Fatou S.");
        assertThat(list).extracting(dto -> dto.weightKg() == null ? null
                        : dto.weightKg().stripTrailingZeros().toPlainString())
                .containsExactly(null, "1", "5", null);
        // Destinataire retiré sur bid4 : masqué ; celui de bid3 reste.
        assertThat(list).extracting(PendingConfirmationDto::recipientName)
                .containsExactly(null, null, null, "Mariam D.");
        // Mode de paiement de chaque colis, lu sur les colis déjà chargés en lot (aucune requête de plus).
        assertThat(list).extracting(PendingConfirmationDto::paymentMethod)
                .containsExactly("STRIPE", "CASH", "STRIPE", "MOBILE_MONEY");
        // Une lecture par type d'entité pour toute la liste, et les liens destinataire des seules livraisons.
        verify(bidRepository).findAllById(Set.of(bidId, bid2.getId(), bid3.getId(), bid4.getId()));
        verify(announcementRepository).findAllById(Set.of(annId));
        verify(userRepository).findAllByIdIncludingDeleted(Set.of(otherId, sender2, sender3));
        verify(recipientVisibility).hiddenFromTraveler(Set.of(bid3.getId(), bid4.getId()));
        org.mockito.Mockito.verifyNoMoreInteractions(bidRepository, announcementRepository, recipientVisibility);
    }

    @Test
    void arrivalDay_endOfTheRangeFirst_thenArrival_thenDeparture() {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setDepartureDate(LocalDate.of(2026, 11, 20));
        assertThat(PendingConfirmationsService.arrivalDay(a)).isEqualTo(LocalDate.of(2026, 11, 20));
        a.setArrivalDate(LocalDate.of(2026, 11, 21));
        assertThat(PendingConfirmationsService.arrivalDay(a)).isEqualTo(LocalDate.of(2026, 11, 21));
        a.setArrivalDateMax(LocalDate.of(2026, 12, 3));
        assertThat(PendingConfirmationsService.arrivalDay(a)).isEqualTo(LocalDate.of(2026, 12, 3));
    }

    @Test
    void recipientName_isFirstNameAndInitial_andNeverAContactDetail() {
        bid.setRecipientName("Kadi Traoré");
        assertThat(PendingConfirmationsService.recipientName(bid)).isEqualTo("Kadi T.");
        bid.setRecipientName("Kadi");
        assertThat(PendingConfirmationsService.recipientName(bid)).isEqualTo("Kadi");
        bid.setRecipientName("kadi@exemple.com +221771234567");
        assertThat(PendingConfirmationsService.recipientName(bid)).isNull();
        bid.setRecipientName(null);
        assertThat(PendingConfirmationsService.recipientName(bid)).isNull();
    }

    @Test
    void everyKind_hasItsScreenFields() {
        assertThat(PendingConfirmationsService.SCREEN_FIELDS).containsOnlyKeys(
                "ASK_SENDER_HANDOVER", "CONFIRM_HANDOVER", "HANDOVER_DENIED_NOTICE",
                "ASK_TRAVELER_DELIVERY", "CONFIRM_DELIVERY", "DELIVERY_DENIED");
    }

    // ── Aides ────────────────────────────────────────────────────────────────

    /** Tout ce que les écrans peuvent afficher est renseigné : chaque test dit ce qui en sort. */
    private void fillScreenSources() {
        bid.setHandoverDeadline(NOW_UTC.plusHours(8));
        bid.setRecipientName("Kadi Traoré");
        announcement.setDepartureDate(LocalDate.of(2026, 11, 29));
        announcement.setArrivalDate(LocalDate.of(2026, 11, 30));
        announcement.setDeliveryAddressLabel("Cocody, Abidjan");
        other.setAvatarUrl("avatars/" + otherId + ".jpg");
    }

    /** Aucun champ d'écran hors {@code expected} : ce qu'un écran n'affiche pas ne sort pas. */
    private static void assertNoScreenFieldBut(PendingConfirmationDto dto, String... expected) {
        java.util.Map<String, Object> fields = new java.util.LinkedHashMap<>();
        fields.put("handoverDeadline", dto.handoverDeadline());
        fields.put("arrivalCity", dto.arrivalCity());
        fields.put("arrivalDate", dto.arrivalDate());
        fields.put("recipientName", dto.recipientName());
        fields.put("deliveryPlace", dto.deliveryPlace());
        fields.put("weightKg", dto.weightKg());
        fields.put("contentCategory", dto.contentCategory());
        fields.put("counterpartAvatarUrl", dto.counterpartAvatarUrl());
        fields.values().removeIf(java.util.Objects::isNull);
        assertThat(fields.keySet()).containsExactlyInAnyOrder(expected);
    }

    private BidEntity otherBid(UUID senderId, BidStatus status, String recipient, String weight) {
        BidEntity b = new BidEntity();
        ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
        b.setAnnouncementId(annId);
        b.setSenderId(senderId);
        b.setStatus(status);
        b.setRecipientName(recipient);
        b.setWeightKg(new BigDecimal(weight));
        return b;
    }

    private HandoverDeclarationEntity declarationOf(BidEntity b, DeclarationStage stage, DeclarationStatus status,
                                                    int hoursAgo) {
        HandoverDeclarationEntity d = declaration(stage, status);
        d.setBidId(b.getId());
        d.setDeclaredAt(NOW_UTC.minusHours(hoursAgo));
        return d;
    }

    private PendingConfirmationsService newService(boolean enabled) {
        DeclarationProperties props = new DeclarationProperties(enabled, Duration.ofHours(2), Duration.ofHours(2), 5,
                Duration.ofHours(1), LocalTime.of(22, 0), LocalTime.of(7, 0), Duration.ofHours(48),
                List.of(Duration.ofHours(24), Duration.ofHours(44)), Duration.ofHours(24), "0 0/15 * * * *");
        return new PendingConfirmationsService(declarations, bidRepository, announcementRepository, userRepository,
                storageService, props, recipientVisibility, externalQuestions,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private HandoverDeclarationEntity declaration(DeclarationStage stage, DeclarationStatus status) {
        HandoverDeclarationEntity d = new HandoverDeclarationEntity();
        ReflectionTestUtils.setField(d, "id", UUID.randomUUID());
        d.setBidId(bidId);
        d.setAnnouncementId(annId);
        d.setStage(stage);
        d.setStatus(status);
        d.setDeclaredBy(stage == DeclarationStage.HANDOVER ? DeclarationParty.SENDER : DeclarationParty.TRAVELER);
        d.setDeclaredAt(NOW_UTC.minusHours(2));
        return d;
    }

    private static UserEntity user(UUID id, String first, String last) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", id);
        u.setFirstName(first);
        u.setLastName(last);
        return u;
    }
}
