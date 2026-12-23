package com.yadony.api.notifications;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class NotificationPrefsServiceTest {

    @Mock NotificationPrefsJpaRepository repository;
    @Mock UserRepository userRepository;
    @InjectMocks NotificationPrefsService service;

    private static final String FIREBASE_UID = "uid-test";
    private static final UUID USER_ID = UUID.randomUUID();
    private final UserEntity user = new UserEntity();

    @BeforeEach
    void setUp() {
        user.setFirebaseUid(FIREBASE_UID);
        ReflectionTestUtils.setField(user, "id", USER_ID);
        lenient().when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
    }

    @Test
    void getPrefs_noRowExists_returnsDefaults() {
        when(repository.findById(USER_ID)).thenReturn(Optional.empty());
        NotificationPrefsDto result = service.getPrefs(FIREBASE_UID);
        assertThat(result.pushActivityBids()).isTrue();
        assertThat(result.pushActivityNegotiations()).isTrue();
        assertThat(result.pushMessages()).isTrue();
        assertThat(result.pushTripReminder()).isTrue();
        assertThat(result.pushPromo()).isFalse();
        assertThat(result.pushMissedCalls()).isTrue();
        assertThat(result.pushTravelerAutomations()).isTrue();
        assertThat(result.pushRemindersTips()).isTrue();
    }

    @Test
    void getPrefs_rowExists_returnsStoredValues() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(buildEntity(false, false, false, false, true)));
        NotificationPrefsDto result = service.getPrefs(FIREBASE_UID);
        assertThat(result.pushActivityBids()).isFalse();
        assertThat(result.pushPromo()).isTrue();
    }

    @Test
    void upsert_noRowExists_createsRow() {
        when(repository.findById(USER_ID)).thenReturn(Optional.empty());
        service.upsert(FIREBASE_UID, new NotificationPrefsDto(false, true, true, false, true, true));
        ArgumentCaptor<NotificationPrefsEntity> captor = ArgumentCaptor.forClass(NotificationPrefsEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().getUserId()).isEqualTo(USER_ID);
        assertThat(captor.getValue().isPushActivityBids()).isFalse();
        assertThat(captor.getValue().isPushPromo()).isTrue();
    }

    @Test
    void upsert_rowExists_updatesRow() {
        NotificationPrefsEntity existing = buildEntity(true, true, true, true, false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(existing));
        service.upsert(FIREBASE_UID, new NotificationPrefsDto(false, false, false, false, true, true));
        ArgumentCaptor<NotificationPrefsEntity> captor = ArgumentCaptor.forClass(NotificationPrefsEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().isPushActivityBids()).isFalse();
        assertThat(captor.getValue().isPushPromo()).isTrue();
    }

    @Test
    void isAllowed_criticalTypes_alwaysReturnTrue() {
        assertThat(service.isAllowed(USER_ID, "PAYMENT_RELEASED")).isTrue();
        assertThat(service.isAllowed(USER_ID, "DELIVERY_CONFIRMED")).isTrue();
        assertThat(service.isAllowed(USER_ID, "DISPUTE_OPENED")).isTrue();
        verifyNoInteractions(repository);
    }

    @Test
    void isAllowed_nullType_returnsTrue() {
        assertThat(service.isAllowed(USER_ID, null)).isTrue();
        verifyNoInteractions(repository);
    }

    @Test
    void isAllowed_unknownType_returnsTrue() {
        assertThat(service.isAllowed(USER_ID, "UNKNOWN_TYPE")).isTrue();
    }

    @Test
    void isAllowed_noRowExists_returnsTrueByDefault() {
        when(repository.findById(USER_ID)).thenReturn(Optional.empty());
        assertThat(service.isAllowed(USER_ID, "BID_CREATED")).isTrue();
    }

    @Test
    void isAllowed_bidType_withPrefDisabled_returnsFalse() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(buildEntity(false, true, true, true, false)));
        assertThat(service.isAllowed(USER_ID, "BID_CREATED")).isFalse();
        assertThat(service.isAllowed(USER_ID, "BID_ACCEPTED")).isFalse();
        assertThat(service.isAllowed(USER_ID, "TRIP_CANCELLED")).isFalse();
        for (String type : new String[]{"RECIPIENT_PARCEL_INCOMING", "RECIPIENT_PARCEL_DEPARTED",
                "RECIPIENT_PARCEL_ARRIVED", "RECIPIENT_PARCEL_DELIVERED", "RECIPIENT_CONFIRMED", "RECIPIENT_DECLINED", "RECIPIENT_WITHDRAWN", "RECIPIENT_REPLACEMENT_REQUESTED",
                "RECIPIENT_PARCEL_CANCELLED", "RECIPIENT_PARCEL_RESCHEDULED",
                "RECIPIENT_PARCEL_REASSIGNED", "RECIPIENT_CHANGED", "RECIPIENT_PICKUP_UPDATED",
                "RECIPIENT_PARCEL_ANNOUNCED", "RECIPIENT_INVITATION", "RECIPIENT_INVITATION_ACCEPTED",
                "RECIPIENT_INVITATION_DECLINED"}) {
            assertThat(service.isAllowed(USER_ID, type)).as(type).isFalse();
        }
    }

    @Test
    void isAllowed_negotiationType_withPrefDisabled_returnsFalse() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(buildEntity(true, false, true, true, false)));
        assertThat(service.isAllowed(USER_ID, "negotiation_started")).isFalse();
        assertThat(service.isAllowed(USER_ID, "request_accepted")).isFalse();
    }

    /** Un message du support suit l'interrupteur « Messages » : il s'affiche dans l'onglet Messages. */
    @Test
    void isAllowed_supportMessage_followsTheMessagesPref() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(buildEntity(true, true, false, true, false)));
        assertThat(service.isAllowed(USER_ID, "SUPPORT_MESSAGE")).isFalse();
    }

    @Test
    void isAllowed_newMessage_withPrefDisabled_returnsFalse() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(buildEntity(true, true, false, true, false)));
        assertThat(service.isAllowed(USER_ID, "NEW_MESSAGE")).isFalse();
    }

    /**
     * FLUTTER-GB (d) : l'interrupteur de pushTripReminder a quitté l'application. Un
     * utilisateur qui l'avait coupé ne doit plus être privé de « Bon voyage » sans recours.
     */
    @Test
    void isAllowed_tripInProgress_ignoresTheHiddenTripReminderPref() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(buildEntity(true, true, true, false, false)));
        assertThat(service.isAllowed(USER_ID, "TRIP_IN_PROGRESS")).isTrue();
    }

    /**
     * Rappels de départ et d'arrivée du suivi voyageur : même interrupteur visible que « Bon
     * voyage » (pushRemindersTips), jamais le pushTripReminder caché.
     */
    @Test
    void isAllowed_tripPrompts_followRemindersTipsPref() {
        NotificationPrefsEntity e = buildEntity(true, true, true, false, false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));
        assertThat(service.isAllowed(USER_ID, "TRIP_DEPARTURE_PROMPT")).isTrue();
        assertThat(service.isAllowed(USER_ID, "TRIP_ARRIVAL_PROMPT")).isTrue();
        e.setPushRemindersTips(false);
        assertThat(service.isAllowed(USER_ID, "TRIP_DEPARTURE_PROMPT")).isFalse();
        assertThat(service.isAllowed(USER_ID, "TRIP_ARRIVAL_PROMPT")).isFalse();
    }

    @Test
    void isAllowed_remindersTipsFamily_followsRemindersTipsPref() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setPushRemindersTips(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));
        assertThat(service.isAllowed(USER_ID, "TRIP_IN_PROGRESS")).isFalse();
        assertThat(service.isAllowed(USER_ID, "FIRST_ACTION_REMINDER")).isFalse();
    }

    @Test
    void isAllowed_missedCall_followsMissedCallsPref() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setPushMissedCalls(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));
        assertThat(service.isAllowed(USER_ID, "CALL_MISSED")).isFalse();
        assertThat(service.isAllowed(USER_ID, "NEW_MESSAGE")).isTrue();
    }

    @Test
    void isAllowed_travelerAutomations_followAutomationsPref() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setPushTravelerAutomations(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));
        for (String type : new String[]{"automation_capacity_free", "automation_loyal_sender",
                "automation_last_minute"}) {
            assertThat(service.isAllowed(USER_ID, type)).as(type).isFalse();
        }
    }

    @Test
    void isAllowed_newFamilies_allowedWhenPrefsEnabled() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(buildEntity(true, true, true, true, false)));
        for (String type : new String[]{"CALL_MISSED", "automation_last_minute", "FIRST_ACTION_REMINDER"}) {
            assertThat(service.isAllowed(USER_ID, type)).as(type).isTrue();
        }
    }

    @Test
    void isAllowed_remainingNegotiationTypes_followNegotiationsPref() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(buildEntity(true, false, true, true, false)));
        for (String type : new String[]{"negotiation_trip_changed", "negotiation_commission_pending",
                "negotiation_commission_declined", "negotiation_commission_expired",
                "negotiation_deposit_pending", "negotiation_deposit_reverted",
                "bid_negotiation_message", "bid_negotiation_expired", "BID_NEGOTIATION_COMMISSION_DUE"}) {
            assertThat(service.isAllowed(USER_ID, type)).as(type).isFalse();
        }
    }

    @Test
    void isAllowed_tripArrivedAndRemovals_followBidsPref() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(buildEntity(false, true, true, true, false)));
        for (String type : new String[]{"TRIP_ARRIVED", "PACKAGE_REQUEST_REMOVED",
                "RECIPIENT_INVITATION_REMOVED"}) {
            assertThat(service.isAllowed(USER_ID, type)).as(type).isFalse();
        }
    }

    /** V342 : reçus, décisions et compte partent toujours ; récapitulatifs et alertes suivent leur réglage. */
    @Test
    void isEmailAllowed_followsItsFamily() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setEmailRecaps(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));

        assertThat(service.isEmailAllowed(USER_ID, NotificationEmailPolicy.Kind.RECAP)).isFalse();
        assertThat(service.isEmailAllowed(USER_ID, NotificationEmailPolicy.Kind.ALERT)).isTrue();
        assertThat(service.isEmailAllowed(USER_ID, NotificationEmailPolicy.Kind.RECEIPT)).isTrue();
        assertThat(service.isEmailAllowed(USER_ID, NotificationEmailPolicy.Kind.DECISION)).isTrue();
        assertThat(service.isEmailAllowed(USER_ID, null)).isFalse();

        e.setEmailRecaps(true);
        e.setEmailAlertsTips(false);
        assertThat(service.isEmailAllowed(USER_ID, NotificationEmailPolicy.Kind.TIP)).isFalse();
        assertThat(service.isEmailAllowed(USER_ID, NotificationEmailPolicy.Kind.RECAP)).isTrue();
    }

    @Test
    void isEmailAllowed_noRow_everythingLeaves() {
        when(repository.findById(USER_ID)).thenReturn(Optional.empty());
        assertThat(service.isEmailAllowed(USER_ID, NotificationEmailPolicy.Kind.ALERT)).isTrue();
    }

    @Test
    void upsert_emailFields_storedWhenSent_keptWhenAbsent() {
        NotificationPrefsEntity existing = buildEntity(true, true, true, true, false);
        existing.setEmailAlertsTips(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(existing));

        service.upsert(FIREBASE_UID, new NotificationPrefsDto(true, true, true, true, false, true,
                null, null, null, null, null, false, null));

        ArgumentCaptor<NotificationPrefsEntity> captor = ArgumentCaptor.forClass(NotificationPrefsEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().isEmailRecaps()).isFalse();
        assertThat(captor.getValue().isEmailAlertsTips()).isFalse();
    }

    @Test
    void getPrefs_returnsTheEmailFields() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setEmailRecaps(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));

        NotificationPrefsDto dto = service.getPrefs(FIREBASE_UID);
        assertThat(dto.emailRecaps()).isFalse();
        assertThat(dto.emailAlertsTips()).isTrue();
        assertThat(NotificationPrefsDto.defaults().emailRecaps()).isTrue();
    }

    private NotificationPrefsEntity roles(boolean sender, boolean trips, boolean recipient) {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setPushActivityBids(sender);
        e.setPushMyTrips(trips);
        e.setPushRecipientParcels(recipient);
        return e;
    }

    /** V340 : « Mes envois » coupé, le voyageur et le destinataire reçoivent toujours. */
    @Test
    void isAllowed_senderPrefOff_onlySilencesWhatTheSenderReceives() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(roles(false, true, true)));
        for (String type : new String[]{"BID_ACCEPTED", "BID_REJECTED", "TRIP_CANCELLED",
                "TRAVELER_INVITE", "BID_SUPPLEMENT_REQUESTED", "RECIPIENT_CONFIRMED", "TRIP_ARRIVED",
                "BID_AMENDMENT_ACCEPTED", "BID_AMENDMENT_DECLINED", "BID_AMENDMENT_NOT_BROUGHT"}) {
            assertThat(service.isAllowed(USER_ID, type)).as(type).isFalse();
        }
        for (String type : new String[]{"BID_CREATED", "BID_SUPPLEMENT_PAID", "RECIPIENT_CHANGED",
                "RECIPIENT_PARCEL_DEPARTED", "RECIPIENT_INVITATION",
                "PARCEL_RETURNED", "MOBILE_MONEY_PAYMENT_CONFIRMED", "BID_AMENDMENT_REQUESTED",
                "BID_AMENDMENT_REMINDER"}) {
            assertThat(service.isAllowed(USER_ID, type)).as(type).isTrue();
        }
    }

    /** V340 : « Mes trajets » coupé, seuls les types reçus en voyageur se taisent. */
    @Test
    void isAllowed_tripsPrefOff_onlySilencesWhatTheTravelerReceives() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(roles(true, false, true)));
        for (String type : new String[]{"BID_CREATED", "TRIP_RESCHEDULE_WITHDRAWN",
                "PARCEL_RETURN_TO_SENDER", "DELIVERY_RETRY_APPOINTMENT", "BID_SUPPLEMENT_PAID_OUT",
                "BID_AMENDMENT_REQUESTED", "BID_AMENDMENT_REMINDER"}) {
            assertThat(service.isAllowed(USER_ID, type)).as(type).isFalse();
        }
        assertThat(service.isAllowed(USER_ID, "BID_ACCEPTED")).isTrue();
        assertThat(service.isAllowed(USER_ID, "RECIPIENT_PARCEL_ARRIVED")).isTrue();
    }

    /** V340 : « Colis pour moi » coupé, seul le suivi du destinataire se tait. */
    @Test
    void isAllowed_recipientPrefOff_onlySilencesTheRecipientFollowUp() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(roles(true, true, false)));
        for (String type : new String[]{"RECIPIENT_PARCEL_INCOMING", "RECIPIENT_PARCEL_ANNOUNCED",
                "RECIPIENT_PARCEL_ARRIVED", "RECIPIENT_PICKUP_UPDATED", "RECIPIENT_INVITATION",
                "RECIPIENT_INVITATION_REMOVED", "RECIPIENT_PARCEL_REASSIGNED"}) {
            assertThat(service.isAllowed(USER_ID, type)).as(type).isFalse();
        }
        assertThat(service.isAllowed(USER_ID, "BID_CREATED")).isTrue();
        assertThat(service.isAllowed(USER_ID, "RECIPIENT_CONFIRMED")).isTrue();
    }

    /** Envoyé aux deux parties : il part tant que l'un des deux rôles est activé. */
    @Test
    void isAllowed_typesSentToBothParties_needBothRolesOffToBeSilenced() {
        String[] shared = {"BID_CANCELLED_BY_ADMIN", "BID_SUPPLEMENT_EXPIRED", "BID_EXPIRED",
                "DELIVERY_NOSHOW_REPORTED", "PARCEL_UNCLAIMED", "MM_PAYMENT_EXPIRED",
                "MOBILE_MONEY_PAYMENT_CONFIRMED", "PARCEL_RETURNED", "RETURN_DEADLINE_WARNING",
                "RETURN_DEADLINE_EXPIRED", "RECIPIENT_DECLINED", "RECIPIENT_WITHDRAWN",
                "BID_AMENDMENT_CANCELLED", "BID_AMENDMENT_EXPIRED", "BID_AMENDMENT_REFUNDED"};
        for (String type : shared) {
            assertThat(NotificationPrefsService.TYPE_TO_PREF.get(type)).as(type)
                    .isEqualTo(NotificationPrefsService.SENDER_OR_TRAVELER);
        }
        when(repository.findById(USER_ID)).thenReturn(
                Optional.of(roles(false, true, false)),
                Optional.of(roles(true, false, false)),
                Optional.of(roles(false, false, true)));
        assertThat(service.isAllowed(USER_ID, "PARCEL_RETURNED")).isTrue();
        assertThat(service.isAllowed(USER_ID, "PARCEL_RETURNED")).isTrue();
        assertThat(service.isAllowed(USER_ID, "PARCEL_RETURNED")).isFalse();
    }

    /** Une application qui ne connaît que « Offres » règle les trois rôles d'un coup, comme avant. */
    @Test
    void upsert_withoutRoleFields_appliesTheOldOffersChoiceToEveryRole() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(roles(true, true, true)));
        service.upsert(FIREBASE_UID, new NotificationPrefsDto(false, true, true, true, false, true));
        ArgumentCaptor<NotificationPrefsEntity> captor = ArgumentCaptor.forClass(NotificationPrefsEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().isPushActivityBids()).isFalse();
        assertThat(captor.getValue().isPushMyTrips()).isFalse();
        assertThat(captor.getValue().isPushRecipientParcels()).isFalse();
    }

    @Test
    void upsert_roleFields_areStoredSeparately() {
        when(repository.findById(USER_ID)).thenReturn(Optional.empty());
        service.upsert(FIREBASE_UID, new NotificationPrefsDto(true, true, true, true, false, true,
                true, true, true, false, true));
        ArgumentCaptor<NotificationPrefsEntity> captor = ArgumentCaptor.forClass(NotificationPrefsEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().isPushActivityBids()).isTrue();
        assertThat(captor.getValue().isPushMyTrips()).isFalse();
        assertThat(captor.getValue().isPushRecipientParcels()).isTrue();
    }

    @Test
    void getPrefs_returnsTheRoleFields() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(roles(true, false, true)));
        NotificationPrefsDto result = service.getPrefs(FIREBASE_UID);
        assertThat(result.pushMyTrips()).isFalse();
        assertThat(result.pushRecipientParcels()).isTrue();
        assertThat(NotificationPrefsDto.defaults().pushMyTrips()).isTrue();
        assertThat(NotificationPrefsDto.defaults().pushRecipientParcels()).isTrue();
    }

    /** FLUTTER-GB (c) : argent, identité, litiges et modération ne se coupent pas. */
    @Test
    void isAllowed_alwaysOnTypes_ignoreEveryPref() {
        for (String type : new String[]{"CARD_EXPIRING", "wallet_topup_confirmed", "wallet_topup_failed", "WALLET_ADJUSTED",
                "STRIPE_ONBOARDING_INCOMPLETE", "KYC_VERIFIED", "KYC_ACTION_REQUIRED", "KYC_RESET",
                "DISPUTE_RESOLVED", "SENDER_NOSHOW_REPORTED", "SENDER_NOSHOW_WITHDRAWN", "NOSHOW_DECISION",
                "ADMIN_BROADCAST", "SYSTEM", "ADMIN_WARNING", "MESSAGING_MUTED", "ACCOUNT_SUSPENDED",
                "REPORT_RESOLVED", "ANNOUNCEMENT_REMOVED", "HANDOVER_REMINDER_H2", "TRIP_RESCHEDULED"}) {
            assertThat(service.isAllowed(USER_ID, type)).as(type).isTrue();
        }
        verifyNoInteractions(repository);
    }

    /** Une application antérieure à V305 n'envoie pas les trois nouveaux champs : inchangés. */
    @Test
    void upsert_legacySixFieldPayload_keepsTheNewPrefsUntouched() {
        NotificationPrefsEntity existing = buildEntity(true, true, true, true, false);
        existing.setPushMissedCalls(false);
        existing.setPushTravelerAutomations(false);
        existing.setPushRemindersTips(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(existing));
        service.upsert(FIREBASE_UID, new NotificationPrefsDto(true, true, true, true, false, true));
        ArgumentCaptor<NotificationPrefsEntity> captor = ArgumentCaptor.forClass(NotificationPrefsEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().isPushMissedCalls()).isFalse();
        assertThat(captor.getValue().isPushTravelerAutomations()).isFalse();
        assertThat(captor.getValue().isPushRemindersTips()).isFalse();
    }

    @Test
    void upsert_newFields_areStored() {
        when(repository.findById(USER_ID)).thenReturn(Optional.empty());
        service.upsert(FIREBASE_UID,
                new NotificationPrefsDto(true, true, true, true, false, true, false, false, false));
        ArgumentCaptor<NotificationPrefsEntity> captor = ArgumentCaptor.forClass(NotificationPrefsEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().isPushMissedCalls()).isFalse();
        assertThat(captor.getValue().isPushTravelerAutomations()).isFalse();
        assertThat(captor.getValue().isPushRemindersTips()).isFalse();
    }

    @Test
    void getPrefs_returnsTheNewFields() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setPushMissedCalls(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));
        NotificationPrefsDto result = service.getPrefs(FIREBASE_UID);
        assertThat(result.pushMissedCalls()).isFalse();
        assertThat(result.pushTravelerAutomations()).isTrue();
        assertThat(result.pushRemindersTips()).isTrue();
    }

    /**
     * L'abonnement voyageur garde son interrupteur par abonnement, mais il lui manquait
     * un garde-fou global : sans mapping, aucun réglage ne pouvait couper ces push.
     * Ils suivent désormais la même préférence que les alertes corridor, l'utilisateur
     * y voyant la même chose — « on me signale un nouveau trajet ».
     */
    /**
     * Relance et « négociation terminée » partagent le type générique {@code negotiation},
     * qui n'était pas dans la table : {@code isAllowed} renvoyant true pour tout type inconnu,
     * aucune préférence ne pouvait les couper.
     */
    @Test
    void isAllowed_genericNegotiationType_followsNegotiationsPref() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(buildEntity(true, false, true, true, false)));
        assertThat(service.isAllowed(USER_ID, "negotiation")).isFalse();
    }

    /** Famille « quelqu'un répond à mon colis » : même interrupteur que les offres reçues. */
    @Test
    void isAllowed_bidFamilyTypes_followBidsPref() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(buildEntity(false, true, true, true, false)));
        assertThat(service.isAllowed(USER_ID, "TRAVELER_INVITE")).isFalse();
        assertThat(service.isAllowed(USER_ID, "CONFIRMATION_CODE_READY")).isFalse();
        assertThat(service.isAllowed(USER_ID, "CONFIRMATION_CODE_BLOCKED")).isFalse();
        assertThat(service.isAllowed(USER_ID, "CONFIRMATION_CODE_REQUESTED")).isFalse();
        assertThat(service.isAllowed(USER_ID, "DELIVERY_NOSHOW_REPORTED")).isFalse();
        assertThat(service.isAllowed(USER_ID, "MM_PAYMENT_PENDING")).isFalse();
        assertThat(service.isAllowed(USER_ID, "MM_PAYMENT_EXPIRED")).isFalse();
        assertThat(service.isAllowed(USER_ID, "BID_CANCELLED_BEFORE_PAYMENT")).isFalse();
    }

    @Test
    void isAllowed_transactionLifecycleTypes_followBidsPref() {
        when(repository.findById(USER_ID)).thenReturn(Optional.of(buildEntity(false, true, true, true, false)));

        assertThat(service.isAllowed(USER_ID, "MOBILE_MONEY_PAYMENT_CONFIRMED")).isFalse();
        assertThat(service.isAllowed(USER_ID, "MOBILE_MONEY_PAYMENT_FAILED")).isFalse();
        assertThat(service.isAllowed(USER_ID, "PARCEL_RETURNED")).isFalse();
        assertThat(service.isAllowed(USER_ID, "PARCEL_RETURN_REQUIRED")).isFalse();
        assertThat(service.isAllowed(USER_ID, "PARCEL_RETURN_TO_SENDER")).isFalse();
        assertThat(service.isAllowed(USER_ID, "RETURN_DEADLINE_WARNING")).isFalse();
        assertThat(service.isAllowed(USER_ID, "RETURN_DEADLINE_EXPIRED")).isFalse();
    }

    @Test
    void isAllowed_travelerNewAnnouncement_followsCorridorAlertsPref() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setPushCorridorAlerts(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));

        assertThat(service.isAllowed(USER_ID, "TRAVELER_NEW_ANNOUNCEMENT")).isFalse();
        assertThat(service.isAllowed(USER_ID, "CORRIDOR_ALERT")).isFalse();
    }

    @Test
    void isAllowed_travelerNewAnnouncement_allowedWhenCorridorAlertsEnabled() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setPushCorridorAlerts(true);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));

        assertThat(service.isAllowed(USER_ID, "TRAVELER_NEW_ANNOUNCEMENT")).isTrue();
    }

    @Test
    void isAllowed_packageMatch_followsPackageMatchPref() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setPushTripPackageMatch(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));

        assertThat(service.isAllowed(USER_ID, "PACKAGE_MATCH")).isFalse();
    }

    @Test
    void isAllowed_packageMatch_allowedWhenPrefEnabled() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setPushTripPackageMatch(true);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));

        assertThat(service.isAllowed(USER_ID, "PACKAGE_MATCH")).isTrue();
    }

    @Test
    void isAllowed_senderInvite_followsPackageMatchPref() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setPushTripPackageMatch(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));

        assertThat(service.isAllowed(USER_ID, "SENDER_INVITE")).isFalse();
    }

    @Test
    void getPackageMatchAlert_noRow_returnsTrueByDefault() {
        when(repository.findById(USER_ID)).thenReturn(Optional.empty());
        assertThat(service.getPackageMatchAlert(FIREBASE_UID)).isTrue();
    }

    @Test
    void getPackageMatchAlert_rowDisabled_returnsFalse() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setPushTripPackageMatch(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));
        assertThat(service.getPackageMatchAlert(FIREBASE_UID)).isFalse();
    }

    @Test
    void setPackageMatchAlert_noRow_createsRowWithValue() {
        when(repository.findById(USER_ID)).thenReturn(Optional.empty());
        service.setPackageMatchAlert(FIREBASE_UID, false);
        ArgumentCaptor<NotificationPrefsEntity> captor = ArgumentCaptor.forClass(NotificationPrefsEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().getUserId()).isEqualTo(USER_ID);
        assertThat(captor.getValue().isPushTripPackageMatch()).isFalse();
    }

    @Test
    void setPackageMatchAlert_rowExists_updatesFlag() {
        NotificationPrefsEntity existing = buildEntity(true, true, true, true, false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(existing));
        service.setPackageMatchAlert(FIREBASE_UID, false);
        ArgumentCaptor<NotificationPrefsEntity> captor = ArgumentCaptor.forClass(NotificationPrefsEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().isPushTripPackageMatch()).isFalse();
    }

    @Test
    void isPackageMatchEnabled_noRow_returnsTrueByDefault() {
        when(repository.findById(USER_ID)).thenReturn(Optional.empty());
        assertThat(service.isPackageMatchEnabled(USER_ID)).isTrue();
    }

    @Test
    void isPackageMatchEnabled_rowDisabled_returnsFalse() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        e.setPushTripPackageMatch(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));
        assertThat(service.isPackageMatchEnabled(USER_ID)).isFalse();
    }

    // Suggestions selon les recherches (V362)

    @Test
    void isAllowed_searchSuggestion_needsItsOwnSwitchAndTheTripAlertsOne() {
        NotificationPrefsEntity e = buildEntity(true, true, true, true, false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(e));
        assertThat(service.isAllowed(USER_ID, "SEARCH_SUGGESTION")).isTrue();

        e.setPushCorridorAlerts(false);
        assertThat(service.isAllowed(USER_ID, "SEARCH_SUGGESTION")).isFalse();

        e.setPushCorridorAlerts(true);
        e.setSearchSuggestions(false);
        assertThat(service.isAllowed(USER_ID, "SEARCH_SUGGESTION")).isFalse();
    }

    @Test
    void disableSearchSuggestions_createsTheRowWhenMissing_andCutsOnlyThatSwitch() {
        when(repository.findById(USER_ID)).thenReturn(Optional.empty());
        service.disableSearchSuggestions(USER_ID);
        ArgumentCaptor<NotificationPrefsEntity> captor = ArgumentCaptor.forClass(NotificationPrefsEntity.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().getUserId()).isEqualTo(USER_ID);
        assertThat(captor.getValue().isSearchSuggestions()).isFalse();
        assertThat(captor.getValue().isPushCorridorAlerts()).isTrue();
        assertThat(captor.getValue().isEmailAlertsTips()).isTrue();
    }

    @Test
    void disableSearchSuggestions_existingRow_isUpdated() {
        NotificationPrefsEntity existing = buildEntity(true, true, true, true, false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(existing));
        service.disableSearchSuggestions(USER_ID);
        verify(repository).save(existing);
        assertThat(existing.isSearchSuggestions()).isFalse();
    }

    @Test
    void upsert_searchSuggestions_nullKeepsStoredValue_andValueIsApplied() {
        NotificationPrefsEntity existing = buildEntity(true, true, true, true, false);
        existing.setSearchSuggestions(false);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(existing));

        // Application antérieure à V362 : le champ n'existe pas, le réglage reste coupé.
        service.upsert(FIREBASE_UID, new NotificationPrefsDto(true, true, true, true, false, true,
                true, true, true, true, true, true, true));
        assertThat(existing.isSearchSuggestions()).isFalse();

        service.upsert(FIREBASE_UID, new NotificationPrefsDto(true, true, true, true, false, true,
                true, true, true, true, true, true, true, true));
        assertThat(existing.isSearchSuggestions()).isTrue();
        assertThat(service.getPrefs(FIREBASE_UID).searchSuggestions()).isTrue();
    }

    @Test
    void defaults_searchSuggestionsOn() {
        assertThat(NotificationPrefsDto.defaults().searchSuggestions()).isTrue();
    }

    /** {@code bids} règle les trois rôles à la fois, comme l'ancien « Offres » (V340). */
    private NotificationPrefsEntity buildEntity(boolean bids, boolean negs, boolean msgs, boolean reminder, boolean promo) {
        NotificationPrefsEntity e = new NotificationPrefsEntity();
        e.setUserId(USER_ID);
        e.setPushActivityBids(bids);
        e.setPushMyTrips(bids);
        e.setPushRecipientParcels(bids);
        e.setPushActivityNegotiations(negs);
        e.setPushMessages(msgs);
        e.setPushTripReminder(reminder);
        e.setPushPromo(promo);
        return e;
    }

    /**
     * Étape 2 du plan bruit : ces types restent dans le feed sans jamais sonner. Aucun type
     * critique ne doit s'y glisser : il perdrait son push et son repli SMS.
     */
    @Test
    void feedOnly_coversSilentTypes_andNeverACriticalOne() {
        assertThat(NotificationPrefsService.isFeedOnly("RECIPIENT_CONFIRMED")).isTrue();
        assertThat(NotificationPrefsService.isFeedOnly("REPORT_RESOLVED")).isTrue();
        assertThat(NotificationPrefsService.isFeedOnly("RECIPIENT_INVITATION_DECLINED")).isTrue();
        assertThat(NotificationPrefsService.isFeedOnly("BID_ACCEPTED")).isFalse();
        assertThat(NotificationPrefsService.isFeedOnly(null)).isFalse();
        assertThat(NotificationPrefsService.FEED_ONLY).hasSize(13)
                .noneMatch(NotificationTypes::isCritical);
    }

    // ── Rappel « roue prête » (V446) ─────────────────────────────────────────

    private static final java.time.LocalDateTime CHOSEN = java.time.LocalDateTime.of(2026, 12, 23, 10, 0);

    /** Seul type éteint quand le compte n'a aucune ligne de préférence : tous les autres partent. */
    @Test
    void rappelDeLaRoue_eteintParDefaut_memeSansLigne() {
        when(repository.findById(USER_ID)).thenReturn(Optional.empty());
        assertThat(service.isAllowed(USER_ID, NotificationTypes.WHEEL_READY)).isFalse();
        assertThat(service.isWheelReminderEnabled(USER_ID)).isFalse();
        assertThat(service.isAllowed(USER_ID, "RATING_REMINDER")).isTrue();
        assertThat(service.getPrefs(FIREBASE_UID).wheelReminder()).isFalse();
        assertThat(NotificationPrefsService.isAlwaysOn(NotificationTypes.WHEEL_READY)).isFalse();
    }

    @Test
    void rappelDeLaRoue_allumePuisEteint_sansToucherLeReste() {
        NotificationPrefsEntity entity = new NotificationPrefsEntity();
        when(repository.findById(USER_ID)).thenReturn(Optional.of(entity));

        service.setWheelReminder(USER_ID, true, CHOSEN);
        assertThat(service.isAllowed(USER_ID, NotificationTypes.WHEEL_READY)).isTrue();
        assertThat(service.isWheelReminderEnabled(USER_ID)).isTrue();
        assertThat(service.getPrefs(FIREBASE_UID).wheelReminder()).isTrue();
        assertThat(service.getPrefs(FIREBASE_UID).pushMessages()).isTrue();
        assertThat(service.getPrefs(FIREBASE_UID).pushPromo()).isFalse();
        service.setWheelReminder(USER_ID, true, CHOSEN.plusDays(1));
        assertThat(ReflectionTestUtils.getField(entity, "wheelReminderSince")).isEqualTo(CHOSEN);

        service.setWheelReminder(USER_ID, false, CHOSEN);
        assertThat(service.isAllowed(USER_ID, NotificationTypes.WHEEL_READY)).isFalse();
    }

    @Test
    void rappelDeLaRoue_parLesReglages_absentInchange() {
        NotificationPrefsEntity entity = new NotificationPrefsEntity();
        entity.setUserId(USER_ID);
        entity.setWheelReminder(true, CHOSEN);
        when(repository.findById(USER_ID)).thenReturn(Optional.of(entity));

        service.upsert(FIREBASE_UID, new NotificationPrefsDto(true, true, true, true, false, true));
        assertThat(entity.isWheelReminder()).isTrue();
        service.upsert(FIREBASE_UID, new NotificationPrefsDto(true, true, true, true, false, true, null, null, null,
                null, null, null, null, null, false));
        assertThat(entity.isWheelReminder()).isFalse();
        service.upsert(FIREBASE_UID, new NotificationPrefsDto(true, true, true, true, false, true, null, null, null,
                null, null, null, null, null, true));
        assertThat(entity.isWheelReminder()).isTrue();
    }
}
