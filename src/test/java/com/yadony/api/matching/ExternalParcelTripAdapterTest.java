package com.yadony.api.matching;

import com.yadony.api.auth.DeclaredPhoneHasher;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.PhoneLookupService;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.StoreRepository;
import com.yadony.api.externalparcels.port.PhonePort;
import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.externalparcels.port.TripPort.ScanRight;
import com.yadony.api.externalparcels.port.TripPort.Side;
import com.yadony.api.externalparcels.port.TripPort.TripView;
import com.yadony.api.matching.reception.ExternalParcelPhoneAdapter;
import com.yadony.api.tracking.StorekeeperPort;
import com.yadony.api.tracking.TrackingActorPolicy;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Ports des colis hors Yadony : kilos et droits sur le trajet, normalisation et confiance du téléphone. */
@DisplayName("Ports des colis hors Yadony : trajets et téléphone")
class ExternalParcelTripAdapterTest {

    private final UUID tripId = UUID.randomUUID();
    private final UUID creatorId = UUID.randomUUID();
    private final UUID departureStoreId = UUID.randomUUID();
    private final UUID arrivalStoreId = UUID.randomUUID();

    private AnnouncementRepository announcements;
    private UserRepository users;
    private StorekeeperPort keepers;
    private EntityManager entityManager;
    private TripPort port;

    @BeforeEach
    void setUp() {
        announcements = mock(AnnouncementRepository.class);
        users = mock(UserRepository.class);
        keepers = mock(StorekeeperPort.class);
        TrackingActorPolicy policy = new TrackingActorPolicy(keepers, mock(StoreRepository.class));
        entityManager = mock(EntityManager.class);
        port = new ExternalParcelTripAdapter(announcements, users, policy, entityManager);
    }

    private AnnouncementEntity trip(CapacityUnit unit, String availableKg) {
        AnnouncementEntity a = new AnnouncementEntity();
        ReflectionTestUtils.setField(a, "id", tripId);
        a.setTransportMode(TransportMode.PLANE);
        a.setCapacityUnit(unit);
        a.setAvailableKg(availableKg == null ? null : new BigDecimal(availableKg));
        a.setTotalKg(new BigDecimal("20"));
        a.setPricePerKg(new BigDecimal("8"));
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setTravelerId(creatorId);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.of(2026, 12, 20));
        a.setDepartureTime(LocalTime.of(14, 30));
        when(announcements.findByIdForUpdate(tripId)).thenReturn(Optional.of(a));
        when(announcements.findById(tripId)).thenReturn(Optional.of(a));
        return a;
    }

    private UserEntity user(UUID id) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", id);
        u.setKycStatus(KycStatus.VERIFIED);
        when(users.findById(id)).thenReturn(Optional.of(u));
        return u;
    }

    @Test
    @DisplayName("lockForExternalParcel : verrouille le trajet et le décrit")
    void lockForExternalParcel_describesTrip() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setDepartureStoreId(departureStoreId);
        a.setArrivalStoreId(arrivalStoreId);
        a.setDepartureCountryCode("FR");
        a.setArrivalCountryCode("SN");

        TripView view = port.lockForExternalParcel(tripId);

        assertThat(view).isEqualTo(new TripView(tripId, creatorId, null, "ACTIVE", true, false,
                arrivalStoreId, "Paris", "Dakar", LocalDateTime.of(2026, 12, 20, 14, 30), "FR", "SN"));
    }

    @Test
    @DisplayName("findForPublicPage : décrit le trajet sans verrou ni relecture ; vide si le trajet n'existe plus")
    void findForPublicPage_describesTripWithoutLock() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setArrivalStoreId(arrivalStoreId);

        Optional<TripView> view = port.findForPublicPage(tripId);

        assertThat(view).isPresent();
        assertThat(view.get().departureCity()).isEqualTo("Paris");
        assertThat(view.get().arrivalCity()).isEqualTo("Dakar");
        assertThat(view.get().arrivalStoreId()).isEqualTo(arrivalStoreId);
        assertThat(view.get().departureAt()).isEqualTo(LocalDateTime.of(2026, 12, 20, 14, 30));
        verify(announcements, never()).findByIdForUpdate(any());
        verify(entityManager, never()).refresh(any());
        assertThat(port.findForPublicPage(UUID.randomUUID())).isEmpty();
    }

    @Test
    @DisplayName("travelerFirstName : prénom du créateur du trajet ; vide sans trajet, sans compte ou sans prénom")
    void travelerFirstName_readsTheCreatorFirstName() {
        trip(CapacityUnit.KG_EXACT, "20");
        UserEntity creator = user(creatorId);
        creator.setFirstName("  Ibrahima ");

        assertThat(port.travelerFirstName(tripId)).contains("Ibrahima");

        creator.setFirstName("   ");
        assertThat(port.travelerFirstName(tripId)).isEmpty();
        creator.setFirstName(null);
        assertThat(port.travelerFirstName(tripId)).isEmpty();
        assertThat(port.travelerFirstName(UUID.randomUUID())).isEmpty();
        when(users.findById(creatorId)).thenReturn(Optional.empty());
        assertThat(port.travelerFirstName(tripId)).isEmpty();
    }

    @Test
    @DisplayName("lockForExternalParcel : le trajet est relu après le verrou (jamais l'instance périmée de la session)")
    void lockForExternalParcel_refreshesTripAfterTheLock() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");

        port.lockForExternalParcel(tripId);

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(entityManager, announcements);
        order.verify(entityManager).flush();
        order.verify(announcements).findByIdForUpdate(tripId);
        order.verify(entityManager).refresh(a);
    }

    @Test
    @DisplayName("reserveKg et releaseKg : même verrou suivi d'une relecture")
    void reserveAndRelease_refreshTripAfterTheLock() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");

        port.reserveKg(tripId, new BigDecimal("2"));
        port.releaseKg(tripId, new BigDecimal("2"));

        verify(entityManager, org.mockito.Mockito.times(2)).refresh(a);
        verify(entityManager, org.mockito.Mockito.times(2)).flush();
    }

    @Test
    @DisplayName("lockForExternalParcel : bateau vendu au m³, perKg faux")
    void lockForExternalParcel_boatPerM3_isNotPerKg() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, null);
        a.setTransportMode(TransportMode.BOAT);
        a.setPricePerM3(new BigDecimal("600"));

        TripView view = port.lockForExternalParcel(tripId);

        assertThat(view.perKg()).isFalse();
        assertThat(view.dedicated()).isFalse();
    }

    @Test
    @DisplayName("lockForExternalParcel : kilo libre, perKg vrai")
    void lockForExternalParcel_kgFree_isPerKg() {
        trip(CapacityUnit.KG_FREE, "20");

        TripView view = port.lockForExternalParcel(tripId);

        assertThat(view.perKg()).isTrue();
        assertThat(view.dedicated()).isFalse();
    }

    @Test
    @DisplayName("lockForExternalParcel : trajet lié à une demande, dedicated vrai")
    void lockForExternalParcel_linkedPackageRequest_isDedicated() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setLinkedPackageRequestId(UUID.randomUUID());

        TripView view = port.lockForExternalParcel(tripId);

        assertThat(view.dedicated()).isTrue();
        assertThat(view.perKg()).isTrue();
    }

    @Test
    @DisplayName("lockForExternalParcel : le porteur apparaît dans carrierIdOrNull")
    void lockForExternalParcel_carrier_isExposed() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        UUID carrierId = UUID.randomUUID();
        ReflectionTestUtils.setField(a, "carrierId", carrierId);

        assertThat(port.lockForExternalParcel(tripId).carrierIdOrNull()).isEqualTo(carrierId);
    }

    @Test
    @DisplayName("lockForExternalParcel : heure absente, départ à minuit ; date absente, départ inconnu")
    void lockForExternalParcel_missingTimeOrDate_fallsBack() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setDepartureTime(null);
        assertThat(port.lockForExternalParcel(tripId).departureAt()).isEqualTo(LocalDateTime.of(2026, 12, 20, 0, 0));

        a.setDepartureDate(null);
        assertThat(port.lockForExternalParcel(tripId).departureAt()).isNull();
    }

    @Test
    @DisplayName("reserveKg et releaseKg : kilos nuls, nuls ou négatifs, IllegalArgumentException sans rien écrire")
    void reserveAndReleaseKg_nonPositive_throwsIllegalArgument() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");

        for (BigDecimal bad : new BigDecimal[] {null, BigDecimal.ZERO, new BigDecimal("-1")}) {
            assertThatThrownBy(() -> port.reserveKg(tripId, bad)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> port.releaseKg(tripId, bad)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(a.getAvailableKg()).isEqualByComparingTo("20");
        verify(announcements, never()).save(any());
    }

    @Test
    @DisplayName("lockForExternalParcel : trajet introuvable, 404 announcement-not-found")
    void lockForExternalParcel_unknownTrip_throws404() {
        when(announcements.findByIdForUpdate(tripId)).thenReturn(Optional.empty());

        YadonyBusinessException e = catchThrowableOfType(YadonyBusinessException.class,
                () -> port.lockForExternalParcel(tripId));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(e.getErrorCode()).isEqualTo("announcement-not-found");
    }

    @Test
    @DisplayName("reserveKg : décrémente les kilos et passe le trajet à FULL à zéro")
    void reserveKg_decrementsAndSwitchesToFullAtZero() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");

        port.reserveKg(tripId, new BigDecimal("8"));
        assertThat(a.getAvailableKg()).isEqualByComparingTo("12");
        assertThat(a.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);

        port.reserveKg(tripId, new BigDecimal("12"));
        assertThat(a.getAvailableKg()).isEqualByComparingTo("0");
        assertThat(a.getStatus()).isEqualTo(AnnouncementStatus.FULL);
        verify(announcements, org.mockito.Mockito.times(2)).save(a);
    }

    @Test
    @DisplayName("reserveKg : au-delà du reste, 422 weight-exceeds-capacity avec remainingKg, rien d'écrit")
    void reserveKg_overRemaining_throws422WithRemainingKg() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "5");

        YadonyBusinessException e = catchThrowableOfType(YadonyBusinessException.class,
                () -> port.reserveKg(tripId, new BigDecimal("5.5")));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(e.getErrorCode()).isEqualTo("weight-exceeds-capacity");
        assertThat(e.getProperties()).containsEntry("remainingKg", new BigDecimal("5"));
        assertThat(a.getAvailableKg()).isEqualByComparingTo("5");
        verify(announcements, never()).save(any());
    }

    @Test
    @DisplayName("reserveKg : kilo libre, rien ne change et rien n'est sauvegardé")
    void reserveKg_onKgFree_changesNothing() {
        AnnouncementEntity a = trip(CapacityUnit.KG_FREE, "20");

        port.reserveKg(tripId, new BigDecimal("500"));

        assertThat(a.getAvailableKg()).isEqualByComparingTo("20");
        assertThat(a.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
        verify(announcements, never()).save(any());
    }

    @Test
    @DisplayName("releaseKg : rend les kilos et rouvre un trajet FULL")
    void releaseKg_restoresAndReopensFullTrip() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "0");
        ReflectionTestUtils.setField(a, "status", AnnouncementStatus.FULL);

        port.releaseKg(tripId, new BigDecimal("6"));

        assertThat(a.getAvailableKg()).isEqualByComparingTo("6");
        assertThat(a.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
        verify(announcements).save(a);
    }

    @Test
    @DisplayName("assertCanAct : le créateur agit des deux côtés")
    void assertCanAct_creator_actsOnBothSides() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setDepartureStoreId(departureStoreId);
        user(creatorId);

        ScanRight right = port.assertCanAct(tripId, creatorId, Side.DEPARTURE);

        assertThat(right).isEqualTo(new ScanRight(creatorId, departureStoreId, "CREATOR"));
        assertThat(port.assertCanAct(tripId, creatorId, Side.ARRIVAL).storeIdOrNull()).isNull();
    }

    @Test
    @DisplayName("assertCanAct : magasinier de départ d'un autre magasin, 403 wrong-store")
    void assertCanAct_departureStorekeeperOfOtherStore_throws403WrongStore() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setDepartureStoreId(departureStoreId);
        UUID keeperId = UUID.randomUUID();
        user(keeperId);
        when(keepers.keeperStores(keeperId)).thenReturn(List.of(
                new StorekeeperPort.KeeperStore(creatorId, UUID.randomUUID())));

        YadonyBusinessException e = catchThrowableOfType(YadonyBusinessException.class,
                () -> port.assertCanAct(tripId, keeperId, Side.DEPARTURE));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(e.getErrorCode()).isEqualTo("wrong-store");
    }

    @Test
    @DisplayName("assertCanAct : inconnu du trajet, 403 forbidden")
    void assertCanAct_stranger_throws403Forbidden() {
        trip(CapacityUnit.KG_EXACT, "20");
        UUID strangerId = UUID.randomUUID();
        user(strangerId);

        YadonyBusinessException e = catchThrowableOfType(YadonyBusinessException.class,
                () -> port.assertCanAct(tripId, strangerId, Side.ARRIVAL));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(e.getErrorCode()).isEqualTo("forbidden");
    }

    @Test
    @DisplayName("assertCanAct : compte introuvable, 404 user-not-found")
    void assertCanAct_unknownUser_throws404() {
        trip(CapacityUnit.KG_EXACT, "20");
        UUID ghost = UUID.randomUUID();
        when(users.findById(ghost)).thenReturn(Optional.empty());

        YadonyBusinessException e = catchThrowableOfType(YadonyBusinessException.class,
                () -> port.assertCanAct(tripId, ghost, Side.ARRIVAL));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(e.getErrorCode()).isEqualTo("user-not-found");
    }

    // ── Équipe du trajet ──────────────────────────────────────────────────────

    @Test
    @DisplayName("isTeamMember : le créateur et le porteur font partie de l'équipe")
    void isTeamMember_creatorAndCarrier_areTeam() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        UUID carrierId = UUID.randomUUID();
        ReflectionTestUtils.setField(a, "carrierId", carrierId);
        user(creatorId);
        user(carrierId);

        assertThat(port.isTeamMember(tripId, creatorId)).isTrue();
        assertThat(port.isTeamMember(tripId, carrierId)).isTrue();
    }

    @Test
    @DisplayName("isTeamMember : magasinier de départ vérifié, oui ; sans KYC vérifié, non")
    void isTeamMember_storekeeper_needsVerifiedKyc() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setDepartureStoreId(departureStoreId);
        UUID keeperId = UUID.randomUUID();
        UserEntity keeper = user(keeperId);
        when(keepers.keeperStores(keeperId)).thenReturn(List.of(
                new StorekeeperPort.KeeperStore(creatorId, departureStoreId)));

        assertThat(port.isTeamMember(tripId, keeperId)).isTrue();

        keeper.setKycStatus(KycStatus.PENDING);
        assertThat(port.isTeamMember(tripId, keeperId)).isFalse();
    }

    @Test
    @DisplayName("isTeamMember : magasinier d'un autre magasin, inconnu, trajet ou compte introuvable : non")
    void isTeamMember_strangers_areNotTeam() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setDepartureStoreId(departureStoreId);
        UUID otherKeeper = UUID.randomUUID();
        user(otherKeeper);
        when(keepers.keeperStores(otherKeeper)).thenReturn(List.of(
                new StorekeeperPort.KeeperStore(creatorId, UUID.randomUUID())));
        UUID strangerId = UUID.randomUUID();
        user(strangerId);
        UUID ghost = UUID.randomUUID();
        when(users.findById(ghost)).thenReturn(Optional.empty());

        assertThat(port.isTeamMember(tripId, otherKeeper)).isFalse();
        assertThat(port.isTeamMember(tripId, strangerId)).isFalse();
        assertThat(port.isTeamMember(tripId, ghost)).isFalse();
        assertThat(port.isTeamMember(UUID.randomUUID(), creatorId)).isFalse();
    }

    // ── Fuseau d'arrivée ──────────────────────────────────────────────────────

    @Test
    @DisplayName("arrivalZone : fuseau de la ville d'arrivée")
    void arrivalZone_fromTheArrivalCity() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setArrivalCountryCode("SN");
        when(announcements.findTimezoneByCityName("Dakar", "SN")).thenReturn(Optional.of("Africa/Dakar"));

        assertThat(port.arrivalZone(tripId)).isEqualTo(ZoneId.of("Africa/Dakar"));
    }

    @Test
    @DisplayName("arrivalZone : sans ville ni pays d'arrivée, fuseau du trajet ; trajet disparu, fuseau par défaut")
    void arrivalZone_fallsBackToTheTripZone_thenTheDefault() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setArrivalCity(null);
        a.setTimezone("America/Toronto");

        assertThat(port.arrivalZone(tripId)).isEqualTo(ZoneId.of("America/Toronto"));
        assertThat(port.arrivalZone(UUID.randomUUID())).isEqualTo(ZoneId.of("Europe/Paris"));
    }

    @Test
    @DisplayName("knownZone : fuseau de la ville du côté demandé, départ ou arrivée")
    void knownZone_fromTheCityOfTheSide() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setDepartureCountryCode("FR");
        a.setArrivalCountryCode("SN");
        when(announcements.findTimezoneByCityName("Paris", "FR")).thenReturn(Optional.of("Europe/Paris"));
        when(announcements.findTimezoneByCityName("Dakar", "SN")).thenReturn(Optional.of("Africa/Dakar"));

        assertThat(port.knownZone(tripId, Side.DEPARTURE))
                .contains(new TripPort.LocalZone(ZoneId.of("Europe/Paris"), true));
        assertThat(port.knownZone(tripId, Side.ARRIVAL))
                .contains(new TripPort.LocalZone(ZoneId.of("Africa/Dakar"), true));
    }

    @Test
    @DisplayName("knownZone : ville inconnue, fuseau principal du pays")
    void knownZone_unknownCity_fallsBackToTheCountry() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setArrivalCity("Village inconnu");
        a.setArrivalCountryCode("CI");
        when(announcements.findTimezoneByCityName("Village inconnu", "CI")).thenReturn(Optional.empty());
        when(announcements.findMainTimezoneByCountryCode("CI")).thenReturn(Optional.of("Africa/Abidjan"));
        when(announcements.countTimezonesByCountryCode("CI")).thenReturn(1L);

        // Un seul fuseau en Côte d'Ivoire : l'heure est bien celle de la ville.
        assertThat(port.knownZone(tripId, Side.ARRIVAL))
                .contains(new TripPort.LocalZone(ZoneId.of("Africa/Abidjan"), true));
    }

    @Test
    @DisplayName("knownZone : ville inconnue d'un pays à plusieurs fuseaux, fuseau du pays mais pas l'heure de la ville")
    void knownZone_unknownCityOfAMultiZoneCountry_isNotTheCitysTime() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setArrivalCity("Springfield");
        a.setArrivalCountryCode("us");
        when(announcements.findTimezoneByCityName("Springfield", "US")).thenReturn(Optional.empty());
        when(announcements.findMainTimezoneByCountryCode("US")).thenReturn(Optional.of("America/New_York"));
        when(announcements.countTimezonesByCountryCode("US")).thenReturn(9L);

        assertThat(port.knownZone(tripId, Side.ARRIVAL))
                .contains(new TripPort.LocalZone(ZoneId.of("America/New_York"), false));
    }

    @Test
    @DisplayName("knownZone : ni ville ni pays connus, trajet disparu : vide, jamais le fuseau de Paris par défaut")
    void knownZone_unknown_isEmpty_neverTheDefaultZone() {
        AnnouncementEntity a = trip(CapacityUnit.KG_EXACT, "20");
        a.setArrivalCity("Village inconnu");
        a.setArrivalCountryCode(null);
        a.setDepartureCity(null);
        a.setDepartureCountryCode(null);
        a.setTimezone("Europe/Paris");
        when(announcements.findTimezoneByCityName(any(), any())).thenReturn(Optional.empty());

        assertThat(port.knownZone(tripId, Side.ARRIVAL)).isEmpty();
        assertThat(port.knownZone(tripId, Side.DEPARTURE)).isEmpty();
        assertThat(port.knownZone(UUID.randomUUID(), Side.ARRIVAL)).isEmpty();
    }

    // ── Téléphone ──────────────────────────────────────────────────────────────

    private FirebaseContactService firebase;
    private PhoneLookupService lookup;

    private PhonePort phones() {
        firebase = mock(FirebaseContactService.class);
        lookup = mock(PhoneLookupService.class);
        return new ExternalParcelPhoneAdapter(users, firebase, lookup,
                new DeclaredPhoneHasher("test-only-declared-phone-hash-key"));
    }

    @Test
    @DisplayName("toE164 : un numéro local sénégalais prend l'indicatif du pays par défaut")
    void toE164_normalizesLocalSenegalNumber() {
        PhonePort phones = phones();

        assertThat(phones.toE164("77 123 45 67", "SN")).contains("+221771234567");
        assertThat(phones.toE164("+221 77 123 45 67", "SN")).contains("+221771234567");
        assertThat(phones.toE164("00221771234567", "FR")).contains("+221771234567");
        assertThat(phones.toE164("06 12 34 56 78", "FR")).contains("+33612345678");
        assertThat(phones.toE164("77 123 45 67", "ZZ")).isEmpty();
        assertThat(phones.toE164("77 123 45 67", null)).isEmpty();
        assertThat(phones.toE164("abc", "SN")).isEmpty();
        assertThat(phones.toE164(null, "SN")).isEmpty();
    }

    @Test
    @DisplayName("toE164 : numéro local sans « + » lu selon le plan de numérotation du pays du trajet")
    void toE164_localNumbers_followTheCountryNumberingPlan() {
        PhonePort phones = phones();

        assertThat(phones.toE164("771234567", "SN")).contains("+221771234567");
        assertThat(phones.toE164("33 823 45 67", "SN")).contains("+221338234567");
        assertThat(phones.toE164("07 07 12 34 56", "CI")).contains("+2250707123456");
        assertThat(phones.toE164("76 12 34 56", "ML")).contains("+22376123456");
        assertThat(phones.toE164("6 77 12 34 56", "CM")).contains("+237677123456");
        assertThat(phones.toE164("0612345678", "FR")).contains("+33612345678");
        // Pays du corridor ajoutés : un trajet vers Conakry, Ouagadougou, Lomé, Cotonou, Niamey ou depuis Bruxelles.
        assertThat(phones.toE164("620 12 34 56", "GN")).contains("+224620123456");
        assertThat(phones.toE164("70 12 34 56", "BF")).contains("+22670123456");
        assertThat(phones.toE164("90 12 34 56", "TG")).contains("+22890123456");
        assertThat(phones.toE164("01 97 12 34 56", "BJ")).contains("+2290197123456");
        assertThat(phones.toE164("96 12 34 56", "NE")).contains("+22796123456");
        assertThat(phones.toE164("0470 12 34 56", "BE")).contains("+32470123456");
    }

    @Test
    @DisplayName("toE164 : numéro local qui ne suit pas le plan du pays, refusé plutôt que deviné")
    void toE164_localNumberNotMatchingThePlan_isRefused() {
        PhonePort phones = phones();

        // Numéro sénégalais saisi côté France (expéditeur à Paris) : jamais lu comme « +33 7 71 23 45 67 ».
        assertThat(phones.toE164("77 123 45 67", "FR")).isEmpty();
        // Avec un « 0 » de tête, qui n'existe pas au Sénégal : jamais « +221 0771234567 ».
        assertThat(phones.toE164("0771234567", "SN")).isEmpty();
        // Trop court ou trop long pour le pays.
        assertThat(phones.toE164("12345", "SN")).isEmpty();
        assertThat(phones.toE164("7712345678", "SN")).isEmpty();
        assertThat(phones.toE164("061234567", "FR")).isEmpty();
        assertThat(phones.toE164("612345678", "FR")).isEmpty();
        assertThat(phones.toE164("0707123456", "ML")).isEmpty();
        // Pays hors du plan connu : pas de devinette.
        assertThat(phones.toE164("612345678", "US")).isEmpty();
        // Un numéro international reste lu tel quel, quel que soit le pays du trajet.
        assertThat(phones.toE164("+221 77 123 45 67", "FR")).contains("+221771234567");
        assertThat(phones.toE164("sn", "sn")).isEmpty();
        assertThat(phones.toE164("771234567", "sn")).contains("+221771234567");
    }

    @Test
    @DisplayName("digitsKey : HMAC des chiffres seuls, jamais le numéro en clair")
    void digitsKey_isKeyedHashOfDigits() {
        PhonePort phones = phones();

        String key = phones.digitsKey("+221771234567");

        assertThat(key).hasSize(64).matches("[0-9a-f]{64}")
                .doesNotContain("221771234567").doesNotContain("771234567");
        assertThat(key).isEqualTo(new DeclaredPhoneHasher("test-only-declared-phone-hash-key").hash("221771234567"));
    }

    @Test
    @DisplayName("digitsKey : deux écritures d'un même numéro donnent la même clé, deux numéros deux clés")
    void digitsKey_sameNumberSameKey_otherNumberOtherKey() {
        PhonePort phones = phones();

        assertThat(phones.digitsKey("00221 77 123 45 67")).isEqualTo(phones.digitsKey("+221771234567"));
        assertThat(phones.digitsKey("+221771234568")).isNotEqualTo(phones.digitsKey("+221771234567"));
    }

    @Test
    @DisplayName("trustedPhoneOf : le numéro vérifié par SMS passe en premier")
    void trustedPhoneOf_smsVerified_isReturned() {
        PhonePort phones = phones();
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", creatorId);
        u.setFirebaseUid("uid-1");
        when(users.findById(creatorId)).thenReturn(Optional.of(u));
        when(firebase.getContact("uid-1")).thenReturn(
                new FirebaseContactService.Contact("+221771234567", null, null));

        assertThat(phones.trustedPhoneOf(creatorId)).contains("+221771234567");
        verify(lookup, never()).trustedDeclaredPhone(any(), any());
    }

    @Test
    @DisplayName("announcementIdsCarriedBy : trajets portés partis depuis 90 jours au plus, 200 au plus")
    void announcementIdsCarriedBy_isBoundedByDepartureAgeAndCount() {
        LocalDate since = LocalDate.now(java.time.ZoneOffset.UTC).minusDays(90);
        when(announcements.findIdsCarriedSince(creatorId, since, org.springframework.data.domain.PageRequest.of(0, 200)))
                .thenReturn(List.of(tripId));

        assertThat(port.announcementIdsCarriedBy(creatorId)).containsExactly(tripId);
    }

    @Test
    @DisplayName("trustedPhoneOf : numéro déclaré seulement, vide ; déclaré validé par Yadony, retenu")
    void trustedPhoneOf_declaredOnly_isEmpty() {
        PhonePort phones = phones();
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", creatorId);
        u.setFirebaseUid("uid-2");
        when(users.findById(creatorId)).thenReturn(Optional.of(u));
        FirebaseContactService.Contact declaredOnly =
                new FirebaseContactService.Contact(null, null, "+221771234567");
        when(firebase.getContact("uid-2")).thenReturn(declaredOnly);
        when(lookup.trustedDeclaredPhone(u, declaredOnly)).thenReturn(Optional.empty());

        assertThat(phones.trustedPhoneOf(creatorId)).isEmpty();

        when(lookup.trustedDeclaredPhone(u, declaredOnly)).thenReturn(Optional.of("+221771234567"));
        assertThat(phones.trustedPhoneOf(creatorId)).contains("+221771234567");
    }

    @Test
    @DisplayName("trustedPhoneOf : compte inconnu, vide")
    void trustedPhoneOf_unknownUser_isEmpty() {
        PhonePort phones = phones();
        when(users.findById(creatorId)).thenReturn(Optional.empty());

        assertThat(phones.trustedPhoneOf(creatorId)).isEmpty();
        assertThat(phones.trustedPhoneOf(null)).isEmpty();
    }
}
