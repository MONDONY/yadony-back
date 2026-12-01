package com.yadony.api.tracking.declaration;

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
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
        verifyNoInteractions(bidRepository, announcementRepository);
    }

    @Test
    void flagOff_is404FeatureDisabled_andNothingIsMarked() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> newService(false).listAndMarkSeen("uid-me"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ex.getErrorCode()).isEqualTo("feature-disabled");
        verify(userRepository, never()).markPendingConfirmationsSeen(any(), any());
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

    // ── Aides ────────────────────────────────────────────────────────────────

    private PendingConfirmationsService newService(boolean enabled) {
        DeclarationProperties props = new DeclarationProperties(enabled, Duration.ofHours(2), Duration.ofHours(2), 5,
                Duration.ofHours(1), LocalTime.of(22, 0), LocalTime.of(7, 0), Duration.ofHours(48),
                List.of(Duration.ofHours(24), Duration.ofHours(44)), Duration.ofHours(24), "0 0/15 * * * *");
        return new PendingConfirmationsService(declarations, bidRepository, announcementRepository, userRepository,
                storageService, props, Clock.fixed(NOW, ZoneOffset.UTC));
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
