package com.yadony.api.company;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.MessageSourceFactory;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.company.dto.AssignedTripResponse;
import com.yadony.api.company.events.CarrierAssignedEvent;
import com.yadony.api.company.events.CarrierRemovedEvent;
import com.yadony.api.company.events.CompanyMemberRemovedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TripCarrierPort;
import com.yadony.api.travelerstatus.WeeklyCapProperties;
import com.yadony.api.travelerstatus.WeeklyTripCapService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CarrierAssignmentServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");

    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);
    private final BidRepository bids = mock(BidRepository.class);
    private final BlockVisibility blocks = mock(BlockVisibility.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CompanyMemberService members = mock(CompanyMemberService.class);
    private final CarrierNotifications carrierNotifications = mock(CarrierNotifications.class);
    private final AuditService audit = mock(AuditService.class);
    private final StoreViews storeViews = mock(StoreViews.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final CompanyPolicy policy = new CompanyPolicy(users, org.mockito.Mockito.mock(com.yadony.api.gppro.CompanyProofRepository.class));

    private CarrierAssignmentService service;
    private WeeklyTripCapService weeklyCap;
    private UserEntity company;
    private UserEntity carrier;
    private UserEntity other;
    private AnnouncementEntity trip;

    private static UserEntity user(String username, boolean isCompany) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
        u.setUsername(username);
        u.setKycStatus(KycStatus.VERIFIED);
        if (isCompany) {
            u.setGpPro(true);
            u.setBusinessName("Acme Transit");
            u.setBusinessCountry("FR");
        }
        return u;
    }

    private static AnnouncementEntity tripOf(UUID creatorId, LocalDate departure) {
        AnnouncementEntity a = new AnnouncementEntity();
        ReflectionTestUtils.setField(a, "id", UUID.randomUUID());
        a.setTravelerId(creatorId);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(departure);
        a.setDepartureTime(LocalTime.of(10, 0));
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setPickupAddressLabel("Gare de Lyon");
        a.setDeliveryAddressLabel("Plateau");
        return a;
    }

    private static void carriedBy(AnnouncementEntity a, UUID carrierId) {
        ReflectionTestUtils.setField(a, "carrierId", carrierId);
    }

    @BeforeEach
    void setUp() {
        company = user("acme", true);
        carrier = user("moussa", false);
        other = user("rival", true);
        for (UserEntity u : List.of(company, carrier, other)) {
            when(users.findById(u.getId())).thenReturn(Optional.of(u));
            when(users.findByIdForUpdate(u.getId())).thenReturn(Optional.of(u));
        }
        trip = tripOf(company.getId(), LocalDate.of(2026, 12, 10));
        when(announcements.findById(trip.getId())).thenReturn(Optional.of(trip));
        when(members.isAcceptedMember(company.getId(), carrier.getId())).thenReturn(true);
        weeklyCap = new WeeklyTripCapService(announcements, users, policy,
                new WeeklyCapProperties(true, 3, LocalDate.of(2000, 1, 1)), Clock.fixed(NOW, ZoneOffset.UTC));
        service = new CarrierAssignmentService(announcements, bids, users, policy, members, audit,
                events, Clock.fixed(NOW, ZoneOffset.UTC), CompanyProperties.defaults(true), blocks, weeklyCap, storeViews,
                rules(CompanyProperties.defaults(true)));
    }

    private static StoreRules rules(CompanyProperties properties) {
        return new StoreRules(org.mockito.Mockito.mock(CompanyMemberRepository.class),
                org.mockito.Mockito.mock(StoreRepository.class), properties);
    }

    /** Magasins allumés ({@code yadony.company.stores.enabled}). */
    private void storesOn() {
        service = new CarrierAssignmentService(announcements, bids, users, policy, members, audit,
                events, Clock.fixed(NOW, ZoneOffset.UTC), CompanyProperties.defaults(true, true), blocks, weeklyCap, storeViews,
                rules(CompanyProperties.defaults(true, true)));
    }

    /** Semaine du départ de {@code trip} (jeudi 10 décembre 2026) : lundi 7 au dimanche 13. */
    private static final LocalDate TRIP_MONDAY = LocalDate.of(2026, 12, 7);

    private void carrierWeek(UUID carrierId, long used) {
        when(announcements.countCreatedOrCarriedByDepartureDate(carrierId, TRIP_MONDAY, TRIP_MONDAY.plusDays(6)))
                .thenReturn(used);
    }

    private void assertRefused(Runnable call, HttpStatus status, String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getErrorCode()).isEqualTo(code);
        });
        verify(announcements, never()).assignCarrier(any(), any());
    }

    @Test
    void assign_member_with_verified_kyc_sets_carrier_and_notifies() {
        service.assign(trip.getId(), company.getId(), carrier.getId());

        verify(users).findByIdForUpdate(company.getId());
        verify(announcements).assignCarrier(trip.getId(), carrier.getId());
        verify(audit).log(eq("ANNOUNCEMENT"), eq(trip.getId()), eq("CARRIER_ASSIGNED"), eq(company.getId()),
                argThat(p -> carrier.getId().toString().equals(p.get("carrierId"))));
        verify(events).publishEvent(new CarrierAssignedEvent(trip.getId(), company.getId(), carrier.getId()));
    }

    @Test
    void assign_non_member_is_rejected() {
        when(members.isAcceptedMember(company.getId(), carrier.getId())).thenReturn(false);

        assertRefused(() -> service.assign(trip.getId(), company.getId(), carrier.getId()),
                HttpStatus.UNPROCESSABLE_ENTITY, "carrier-not-member");
    }

    @Test
    void carrier_must_be_traveler_link_a_storekeeper_link_does_not_make_a_carrier() {
        // La personne est magasinière acceptée de la société mais n'a aucun lien voyageur.
        when(members.isAcceptedMember(company.getId(), carrier.getId())).thenReturn(false);
        when(members.isAcceptedMember(company.getId(), carrier.getId(), CompanyMemberRole.STOREKEEPER))
                .thenReturn(true);

        assertRefused(() -> service.assign(trip.getId(), company.getId(), carrier.getId()),
                HttpStatus.UNPROCESSABLE_ENTITY, "carrier-not-member");
        verify(announcements, never()).assignCarrier(any(), any());
    }

    @Test
    void assign_member_blocked_by_the_company_is_rejected_as_not_member() {
        when(blocks.isHidden(company.getId(), carrier.getId())).thenReturn(true);
        carrier.setKycStatus(KycStatus.PENDING);

        assertRefused(() -> service.assign(trip.getId(), company.getId(), carrier.getId()),
                HttpStatus.UNPROCESSABLE_ENTITY, "carrier-not-member");
    }

    @Test
    void assign_member_who_blocked_the_company_is_rejected_as_not_member() {
        when(blocks.isHidden(carrier.getId(), company.getId())).thenReturn(true);
        carrier.setKycStatus(KycStatus.PENDING);

        assertRefused(() -> service.assign(trip.getId(), company.getId(), carrier.getId()),
                HttpStatus.UNPROCESSABLE_ENTITY, "carrier-not-member");
        assertRefused(() -> service.assignOnCreate(trip, carrier.getId()),
                HttpStatus.UNPROCESSABLE_ENTITY, "carrier-not-member");
    }

    @Test
    void assign_suspended_or_banned_member_is_rejected_as_not_member() {
        for (UserStatus barred : List.of(UserStatus.SUSPENDED, UserStatus.BANNED)) {
            carrier.setStatus(barred);

            assertRefused(() -> service.assign(trip.getId(), company.getId(), carrier.getId()),
                    HttpStatus.UNPROCESSABLE_ENTITY, "carrier-not-member");
        }
    }

    @Test
    void assign_member_without_verified_kyc_is_422() {
        carrier.setKycStatus(KycStatus.PENDING);

        assertRefused(() -> service.assign(trip.getId(), company.getId(), carrier.getId()),
                HttpStatus.UNPROCESSABLE_ENTITY, "carrier-kyc-required");
    }

    @Test
    void assign_after_departure_is_409() {
        trip.setDepartureDate(LocalDate.of(2026, 11, 27));

        assertRefused(() -> service.assign(trip.getId(), company.getId(), carrier.getId()),
                HttpStatus.CONFLICT, "trip-already-started");
    }

    @Test
    void assign_after_traveler_said_departed_is_409() {
        trip.setDepartedAt(OffsetDateTime.parse("2026-11-28T08:00:00Z"));

        assertRefused(() -> service.assign(trip.getId(), company.getId(), carrier.getId()),
                HttpStatus.CONFLICT, "trip-already-started");
    }

    @Test
    void change_or_remove_after_a_remittance_scanned_is_409() {
        carriedBy(trip, carrier.getId());
        UserEntity second = user("awa", false);
        when(users.findById(second.getId())).thenReturn(Optional.of(second));
        when(members.isAcceptedMember(company.getId(), second.getId())).thenReturn(true);
        when(announcements.countRemittedBids(trip.getId())).thenReturn(1L);

        assertRefused(() -> service.assign(trip.getId(), company.getId(), second.getId()),
                HttpStatus.CONFLICT, "carrier-locked-parcel-remitted");
        assertRefused(() -> service.assign(trip.getId(), company.getId(), null),
                HttpStatus.CONFLICT, "carrier-locked-parcel-remitted");
    }

    @Test
    void carrier_can_change_after_store_depart_but_not_after_transit() {
        // Point tranché 2 : avec un magasin de départ, le colis reçu au magasin (DEPART) reste chez la société ; le
        // porteur ne se fige qu'à la remise au voyageur (TRANSIT).
        storesOn();
        trip.setDepartureStoreId(UUID.randomUUID());
        carriedBy(trip, carrier.getId());
        when(announcements.countRemittedBids(trip.getId())).thenReturn(3L);
        when(announcements.existsHandedToCarrierOrDepartedBy(trip.getId(), carrier.getId())).thenReturn(false);

        service.assign(trip.getId(), company.getId(), null);

        verify(announcements).assignCarrier(trip.getId(), null);
        InOrder order = inOrder(users, bids, announcements);
        order.verify(users).findByIdForUpdate(company.getId());
        order.verify(bids).lockByAnnouncementIdAndStatusIn(trip.getId(),
                EnumSet.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT));
        order.verify(announcements).existsHandedToCarrierOrDepartedBy(trip.getId(), carrier.getId());

        // remise au voyageur (TRANSIT) : le porteur est figé
        org.mockito.Mockito.clearInvocations(announcements);
        carriedBy(trip, carrier.getId());
        when(announcements.existsHandedToCarrierOrDepartedBy(trip.getId(), carrier.getId())).thenReturn(true);
        assertRefused(() -> service.assign(trip.getId(), company.getId(), null),
                HttpStatus.CONFLICT, "carrier-locked-parcel-remitted");
    }

    @Test
    void carrier_freeze_without_store_unchanged() {
        carriedBy(trip, carrier.getId());
        when(announcements.countRemittedBids(trip.getId())).thenReturn(1L);

        assertRefused(() -> service.assign(trip.getId(), company.getId(), null),
                HttpStatus.CONFLICT, "carrier-locked-parcel-remitted");
        verify(announcements, never()).existsHandedToCarrierOrDepartedBy(any(), any());
    }

    @Test
    void carrier_frozen_on_store_trip_once_he_scanned_a_depart_himself() {
        // Décision A (relecture tour 1) : le porteur qui a scanné lui-même la remise (DEPART à son nom) tient le colis.
        storesOn();
        trip.setDepartureStoreId(UUID.randomUUID());
        carriedBy(trip, carrier.getId());
        when(announcements.existsHandedToCarrierOrDepartedBy(trip.getId(), carrier.getId())).thenReturn(true);

        assertRefused(() -> service.assign(trip.getId(), company.getId(), null),
                HttpStatus.CONFLICT, "carrier-locked-parcel-remitted");
    }

    @Test
    void carrier_freeze_with_store_but_flag_off_is_at_depart_as_before() {
        // Drapeau éteint (service par défaut) : règles d'avant, même si le trajet garde un magasin de départ.
        trip.setDepartureStoreId(UUID.randomUUID());
        carriedBy(trip, carrier.getId());
        when(announcements.countRemittedBids(trip.getId())).thenReturn(1L);

        assertRefused(() -> service.assign(trip.getId(), company.getId(), null),
                HttpStatus.CONFLICT, "carrier-locked-parcel-remitted");
        verify(announcements, never()).existsHandedToCarrierOrDepartedBy(any(), any());
    }

    @Test
    void member_removed_keeps_store_trip_carrier_only_after_a_transit() {
        storesOn();
        AnnouncementEntity atStore = tripOf(company.getId(), LocalDate.of(2026, 12, 12));
        atStore.setDepartureStoreId(UUID.randomUUID());
        carriedBy(atStore, carrier.getId());
        AnnouncementEntity handed = tripOf(company.getId(), LocalDate.of(2026, 12, 13));
        handed.setDepartureStoreId(UUID.randomUUID());
        carriedBy(handed, carrier.getId());
        when(announcements.findByTravelerIdAndCarrierId(company.getId(), carrier.getId()))
                .thenReturn(List.of(atStore, handed));
        when(announcements.existsHandedToCarrierOrDepartedBy(atStore.getId(), carrier.getId())).thenReturn(false);
        when(announcements.existsHandedToCarrierOrDepartedBy(handed.getId(), carrier.getId())).thenReturn(true);

        assertThat(service.detachFromUpcoming(company.getId(), carrier.getId())).isEqualTo(1);
        verify(announcements).assignCarrier(atStore.getId(), null);
        verify(announcements, never()).assignCarrier(handed.getId(), null);
    }

    @Test
    void the_trip_live_bids_are_locked_after_the_company_and_before_the_remittance_count() {
        carriedBy(trip, carrier.getId());

        service.assign(trip.getId(), company.getId(), null);

        InOrder order = inOrder(users, bids, announcements);
        order.verify(users).findByIdForUpdate(company.getId());
        order.verify(bids).lockByAnnouncementIdAndStatusIn(trip.getId(),
                EnumSet.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT));
        order.verify(announcements).countRemittedBids(trip.getId());
        order.verify(announcements).assignCarrier(trip.getId(), null);
    }

    @Test
    void remove_before_remittance_clears_carrier() {
        carriedBy(trip, carrier.getId());
        when(announcements.countRemittedBids(trip.getId())).thenReturn(0L);

        service.assign(trip.getId(), company.getId(), null);

        verify(announcements).assignCarrier(trip.getId(), null);
        verify(audit).log(eq("ANNOUNCEMENT"), eq(trip.getId()), eq("CARRIER_REMOVED"), eq(company.getId()), anyMap());
        verify(events).publishEvent(new CarrierRemovedEvent(trip.getId(), company.getId(), carrier.getId()));
    }

    @Test
    void change_of_carrier_removes_the_old_one_and_assigns_the_new_one() {
        UserEntity second = user("awa", false);
        when(users.findById(second.getId())).thenReturn(Optional.of(second));
        when(members.isAcceptedMember(company.getId(), second.getId())).thenReturn(true);
        carriedBy(trip, carrier.getId());

        service.assign(trip.getId(), company.getId(), second.getId());

        verify(announcements).assignCarrier(trip.getId(), second.getId());
        verify(events).publishEvent(new CarrierRemovedEvent(trip.getId(), company.getId(), carrier.getId(), true));
        verify(events).publishEvent(
                new CarrierAssignedEvent(trip.getId(), company.getId(), second.getId(), carrier.getId(), true));
    }

    @Test
    void same_carrier_again_changes_nothing() {
        carriedBy(trip, carrier.getId());

        service.assign(trip.getId(), company.getId(), carrier.getId());

        verify(announcements, never()).assignCarrier(any(), any());
    }

    @Test
    void non_creator_cannot_assign_403() {
        assertRefused(() -> service.assign(trip.getId(), other.getId(), carrier.getId()),
                HttpStatus.FORBIDDEN, "forbidden");
    }

    @Test
    void non_company_creator_cannot_assign_403() {
        company.setBusinessName(null);

        assertRefused(() -> service.assign(trip.getId(), company.getId(), carrier.getId()),
                HttpStatus.FORBIDDEN, "not-a-company");
    }

    @Test
    void the_creator_stays_the_trip_owner_when_a_carrier_is_assigned() {
        carriedBy(trip, carrier.getId());

        assertThat(trip.getCarrierId()).isEqualTo(carrier.getId());
        assertThat(trip.getTravelerId()).isEqualTo(company.getId());
    }

    @Test
    void assign_on_create_assigns_the_requested_member() {
        service.assignOnCreate(trip, carrier.getId());

        verify(users).findByIdForUpdate(company.getId());
        verify(announcements).assignCarrier(trip.getId(), carrier.getId());
        verify(events).publishEvent(new CarrierAssignedEvent(trip.getId(), company.getId(), carrier.getId()));
    }

    @Test
    void assign_on_create_without_carrier_does_nothing() {
        service.assignOnCreate(trip, null);

        verify(announcements, never()).assignCarrier(any(), any());
        verify(users, never()).findByIdForUpdate(any());
    }

    @Test
    void assign_on_create_by_non_company_is_403() {
        company.setGpPro(false);

        assertRefused(() -> service.assignOnCreate(trip, carrier.getId()), HttpStatus.FORBIDDEN, "not-a-company");
    }

    @Test
    void member_removed_event_detaches_only_trips_without_remittance() {
        AnnouncementEntity free = tripOf(company.getId(), LocalDate.of(2026, 12, 12));
        AnnouncementEntity remitted = tripOf(company.getId(), LocalDate.of(2026, 12, 14));
        AnnouncementEntity departed = tripOf(company.getId(), LocalDate.of(2026, 11, 20));
        for (AnnouncementEntity a : List.of(free, remitted, departed)) {
            carriedBy(a, carrier.getId());
        }
        when(announcements.findByTravelerIdAndCarrierId(company.getId(), carrier.getId()))
                .thenReturn(List.of(free, remitted, departed));
        when(announcements.countRemittedBids(free.getId())).thenReturn(0L);
        when(announcements.countRemittedBids(remitted.getId())).thenReturn(2L);
        when(members.isAcceptedMember(company.getId(), carrier.getId())).thenReturn(false);

        new CarrierMemberRemovedListener(service, members, carrierNotifications)
                .onMemberRemoved(new CompanyMemberRemovedEvent(company.getId(), carrier.getId()));

        InOrder order = inOrder(users, bids, announcements);
        order.verify(users).findByIdForUpdate(company.getId());
        order.verify(bids).lockByAnnouncementIdAndStatusIn(eq(free.getId()), any());
        order.verify(announcements).countRemittedBids(free.getId());
        order.verify(announcements).assignCarrier(free.getId(), null);
        verify(bids).lockByAnnouncementIdAndStatusIn(eq(remitted.getId()), any());
        verify(announcements, never()).assignCarrier(eq(remitted.getId()), any());
        verify(announcements, never()).assignCarrier(eq(departed.getId()), any());
        verify(events).publishEvent(new CarrierRemovedEvent(free.getId(), company.getId(), carrier.getId()));
    }

    @Test
    void member_removed_event_for_a_member_accepted_again_detaches_nothing() {
        when(members.isAcceptedMember(company.getId(), carrier.getId())).thenReturn(true);

        new CarrierMemberRemovedListener(service, members, carrierNotifications)
                .onMemberRemoved(new CompanyMemberRemovedEvent(company.getId(), carrier.getId()));

        verify(announcements, never()).findByTravelerIdAndCarrierId(any(), any());
        verify(announcements, never()).assignCarrier(any(), any());
    }

    @Test
    void assigned_trips_dto_has_no_phone_number() throws Exception {
        carriedBy(trip, carrier.getId());
        when(announcements.findByCarrierIdAndStatusInOrderByDepartureDateAsc(eq(carrier.getId()), any()))
                .thenReturn(List.of(trip));
        when(users.findAllById(any())).thenReturn(List.of(company));

        List<AssignedTripResponse> trips = service.assignedTrips(carrier.getId());

        assertThat(trips).singleElement().satisfies(t -> {
            assertThat(t.announcementId()).isEqualTo(trip.getId());
            assertThat(t.companyName()).isEqualTo("Acme Transit");
        });
        String json = new ObjectMapper().findAndRegisterModules().writeValueAsString(trips);
        assertThat(json.toLowerCase()).doesNotContain("phone");
    }

    @Test
    void describe_shows_the_carrier_without_phone_and_nothing_for_an_ordinary_trip() throws Exception {
        carriedBy(trip, carrier.getId());

        TripCarrierPort.TripCarrier shown = service.describe(trip, company, carrier);

        assertThat(shown.state()).isEqualTo("ASSIGNED");
        String json = new ObjectMapper().writeValueAsString(shown.carrier()).toLowerCase();
        assertThat(json).doesNotContain("phone").doesNotContain("username");

        UserEntity individual = user("solo", false);
        AnnouncementEntity ordinary = tripOf(individual.getId(), LocalDate.of(2026, 12, 10));
        assertThat(service.describe(ordinary, individual, null)).isNull();
    }

    @Test
    void describe_without_carrier_is_pending_then_company_fallback_within_48h() {
        assertThat(service.describe(trip, company, null).state()).isEqualTo("PENDING");
        assertThat(service.describe(trip, company, null).carrier()).isNull();

        trip.setDepartureDate(LocalDate.of(2026, 11, 30));

        assertThat(service.describe(trip, company, null).state()).isEqualTo("COMPANY_FALLBACK");
        verify(announcements, never()).assignCarrier(any(), isNull());
    }

    @Test
    void multi_leg_trip_created_in_one_transaction_notifies_the_carrier_once() {
        UUID group = UUID.randomUUID();
        AnnouncementEntity leg2 = tripOf(company.getId(), LocalDate.of(2026, 12, 12));
        trip.setTripGroupId(group);
        leg2.setTripGroupId(group);
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            service.assignOnCreate(trip, carrier.getId());
            service.assignOnCreate(leg2, carrier.getId());
            org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()
                    .forEach(sync -> sync.afterCompletion(0));
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }

        verify(events).publishEvent(new CarrierAssignedEvent(trip.getId(), company.getId(), carrier.getId(), null, true));
        verify(events).publishEvent(new CarrierAssignedEvent(leg2.getId(), company.getId(), carrier.getId(), null, false));
    }

    @Test
    void detach_returns_the_number_of_detached_trips() {
        carriedBy(trip, carrier.getId());
        when(announcements.findByTravelerIdAndCarrierId(company.getId(), carrier.getId())).thenReturn(List.of(trip));

        org.assertj.core.api.Assertions.assertThat(service.detachFromUpcoming(company.getId(), carrier.getId()))
                .isEqualTo(1);
    }

    @Test
    void multi_leg_removal_in_one_transaction_notifies_the_carrier_once() {
        UUID group = UUID.randomUUID();
        AnnouncementEntity leg2 = tripOf(company.getId(), LocalDate.of(2026, 12, 12));
        trip.setTripGroupId(group);
        leg2.setTripGroupId(group);
        carriedBy(trip, carrier.getId());
        carriedBy(leg2, carrier.getId());
        when(announcements.findByTravelerIdAndCarrierId(company.getId(), carrier.getId()))
                .thenReturn(List.of(trip, leg2));
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            service.detachFromUpcoming(company.getId(), carrier.getId());
            org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()
                    .forEach(sync -> sync.afterCompletion(0));
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }

        verify(events).publishEvent(new CarrierRemovedEvent(trip.getId(), company.getId(), carrier.getId(), false, true));
        verify(events).publishEvent(new CarrierRemovedEvent(leg2.getId(), company.getId(), carrier.getId(), false, false));
    }

    // ── Plafond hebdomadaire du porteur ──

    @Test
    void assigning_fourth_carried_trip_is_refused_403() {
        carrierWeek(carrier.getId(), 3);

        assertThatThrownBy(() -> service.assign(trip.getId(), company.getId(), carrier.getId()))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(e.getErrorCode()).isEqualTo("weekly-limit-reached");
                    // Message à la société : c'est le voyageur qui a atteint la limite, avec la date de remise à zéro.
                    assertThat(e.getMessage()).contains("Ce voyageur").contains("3 trajets")
                            .contains("14 décembre 2026");
                });
        verify(announcements, never()).assignCarrier(any(), any());
        verify(events, never()).publishEvent(any(CarrierAssignedEvent.class));

        // Même refus à la création du trajet avec porteur : la création est annulée.
        assertRefused(() -> service.assignOnCreate(trip, carrier.getId()), HttpStatus.FORBIDDEN,
                "weekly-limit-reached");
    }

    @Test
    void carried_trips_count_for_the_carrier() {
        // La société n'est jamais plafonnée sur ses trajets : c'est la semaine du PORTEUR qui est comptée.
        carrierWeek(company.getId(), 40);
        carrierWeek(carrier.getId(), 2);

        service.assign(trip.getId(), company.getId(), carrier.getId());

        verify(announcements).assignCarrier(trip.getId(), carrier.getId());
        verify(announcements).countCreatedOrCarriedByDepartureDate(carrier.getId(), TRIP_MONDAY,
                TRIP_MONDAY.plusDays(6));
        verify(announcements, never()).countCreatedOrCarriedByDepartureDate(eq(company.getId()), any(), any());
    }

    @Test
    void the_carrier_row_is_locked_after_the_company_and_before_the_bids() {
        service.assign(trip.getId(), company.getId(), carrier.getId());

        InOrder order = inOrder(users, bids, announcements);
        order.verify(users).findByIdForUpdate(company.getId());
        order.verify(users).findByIdForUpdate(carrier.getId());
        order.verify(announcements).countCreatedOrCarriedByDepartureDate(carrier.getId(), TRIP_MONDAY,
                TRIP_MONDAY.plusDays(6));
        order.verify(bids).lockByAnnouncementIdAndStatusIn(eq(trip.getId()), any());
        order.verify(announcements).assignCarrier(trip.getId(), carrier.getId());
    }

    @Test
    void removed_carrier_frees_a_slot() {
        // Retirer ne demande aucune place (le compte lit carrier_id, remis à nul : la place se libère d'elle-même).
        carriedBy(trip, carrier.getId());
        carrierWeek(carrier.getId(), 3);

        service.assign(trip.getId(), company.getId(), null);

        verify(announcements).assignCarrier(trip.getId(), null);
        verify(announcements, never()).countCreatedOrCarriedByDepartureDate(any(), any(), any());
        verify(users, never()).findByIdForUpdate(carrier.getId());

        // Remplacer ne compte que le nouveau porteur ; l'ancien, même à 3, n'est pas consulté.
        UserEntity second = user("awa", false);
        when(users.findById(second.getId())).thenReturn(Optional.of(second));
        when(users.findByIdForUpdate(second.getId())).thenReturn(Optional.of(second));
        when(members.isAcceptedMember(company.getId(), second.getId())).thenReturn(true);
        carriedBy(trip, carrier.getId());
        carrierWeek(second.getId(), 2);

        service.assign(trip.getId(), company.getId(), second.getId());

        verify(announcements).assignCarrier(trip.getId(), second.getId());
        verify(announcements, never()).countCreatedOrCarriedByDepartureDate(eq(carrier.getId()), any(), any());
    }

    @Test
    void a_company_member_carrying_is_not_capped() {
        // Un porteur lui-même société (GP Pro avec raison sociale et pays) n'est pas plafonné, ni verrouillé.
        carrier.setGpPro(true);
        carrier.setBusinessName("Moussa Fret");
        carrier.setBusinessCountry("CI");
        carrierWeek(carrier.getId(), 9);

        service.assign(trip.getId(), company.getId(), carrier.getId());

        verify(announcements).assignCarrier(trip.getId(), carrier.getId());
        verify(users, never()).findByIdForUpdate(carrier.getId());
    }

    @Test
    void publishing_a_draft_with_a_carrier_checks_the_carrier_week() {
        trip.setStatus(AnnouncementStatus.DRAFT);
        carriedBy(trip, carrier.getId());
        carrierWeek(carrier.getId(), 3);

        assertRefused(() -> service.assertCarrierCanTake(trip, trip.getDepartureDate()), HttpStatus.FORBIDDEN, "weekly-limit-reached");
        verify(users).findByIdForUpdate(carrier.getId());

        carrierWeek(carrier.getId(), 2);
        service.assertCarrierCanTake(trip, trip.getDepartureDate());

        // Sans porteur : rien à compter.
        AnnouncementEntity bare = tripOf(company.getId(), LocalDate.of(2026, 12, 10));
        service.assertCarrierCanTake(bare, bare.getDepartureDate());
        verify(announcements, org.mockito.Mockito.times(2))
                .countCreatedOrCarriedByDepartureDate(any(), any(), any());
    }

    @Test
    void describe_is_null_while_the_carrier_screens_are_not_in_the_app() {
        carriedBy(trip, carrier.getId());
        CarrierAssignmentService off = new CarrierAssignmentService(announcements, bids, users, policy, members, audit,
                events, Clock.fixed(NOW, ZoneOffset.UTC), CompanyProperties.defaults(false), blocks, weeklyCap, storeViews,
                rules(CompanyProperties.defaults(false)));

        assertThat(off.describe(trip, company, carrier)).isNull();
        assertThat(off.describe(trip, company, null)).isNull();
    }

    // ── Détail d'un trajet confié (écran 32) ───────────────────────────────

    private com.yadony.api.matching.BidEntity parcel(String number, String weight, BidStatus status) {
        com.yadony.api.matching.BidEntity b = new com.yadony.api.matching.BidEntity();
        ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
        b.setAnnouncementId(trip.getId());
        b.setSenderId(other.getId());
        b.setTrackingNumber(number);
        b.setWeightKg(weight == null ? null : new java.math.BigDecimal(weight));
        b.setDescription("Tissus wax");
        b.setRecipientName("Éloïse Traoré");
        b.setRecipientPhone("+2250707070707");
        b.setNegotiatedNetEur(new java.math.BigDecimal("42.00"));
        b.setNegotiatedGrossEur(new java.math.BigDecimal("47.00"));
        b.setStatus(status);
        return b;
    }

    private static com.yadony.api.company.dto.StoreView storeView(String name) {
        return new com.yadony.api.company.dto.StoreView(UUID.randomUUID(), name, "Rue des Jardins, Cocody", "Abidjan",
                "CI", new java.math.BigDecimal("5.359900"), new java.math.BigDecimal("-3.987100"), "Africa/Abidjan",
                null, true, "jusqu'à 18h", "+2250101010101");
    }

    @Test
    void carrier_trip_detail_lists_parcels_without_names_phones_amounts() throws Exception {
        storesOn();
        carriedBy(trip, carrier.getId());
        trip.setDepartureStoreId(UUID.randomUUID());
        trip.setArrivalStoreId(UUID.randomUUID());
        trip.setDeliveryAddressLabel("Rue des Jardins, Cocody");
        when(storeViews.view(trip.getDepartureStoreId(), false)).thenReturn(storeView("Paris 18e"));
        when(storeViews.view(trip.getArrivalStoreId(), false)).thenReturn(storeView("Abidjan Cocody"));
        when(bids.findByAnnouncementIdAndStatusIn(eq(trip.getId()), any())).thenReturn(List.of(
                parcel("DNY000000002", "2.50", BidStatus.IN_TRANSIT),
                parcel("DNY000000001", "3.00", BidStatus.ACCEPTED),
                parcel("DNY000000003", null, BidStatus.ARRIVED)));

        com.yadony.api.company.dto.AssignedTripDetailResponse detail =
                service.assignedTrip(carrier.getId(), trip.getId());

        assertThat(detail.trip().announcementId()).isEqualTo(trip.getId());
        assertThat(detail.trip().companyName()).isEqualTo("Acme Transit");
        assertThat(detail.parcelCount()).isEqualTo(3);
        assertThat(detail.totalWeightKg()).isEqualByComparingTo("5.50");
        assertThat(detail.parcels()).extracting(p -> p.trackingNumber())
                .containsExactly("DNY000000001", "DNY000000002", "DNY000000003");
        assertThat(detail.parcels().get(0).content()).isEqualTo("Tissus wax");
        assertThat(detail.parcels().get(0).deliveryArea()).isEqualTo("Cocody");
        assertThat(detail.parcels().get(0).status()).isEqualTo("ACCEPTED");
        assertThat(detail.departureStore().name()).isEqualTo("Paris 18e");
        assertThat(detail.arrivalStore().name()).isEqualTo("Abidjan Cocody");
        verify(bids).findByAnnouncementIdAndStatusIn(trip.getId(), List.of(BidStatus.ACCEPTED,
                BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED));

        String json = new ObjectMapper().findAndRegisterModules().writeValueAsString(detail);
        assertThat(json.toLowerCase()).doesNotContain("phone").doesNotContain("negotiated").doesNotContain("amount").doesNotContain("price").doesNotContain("42.0").doesNotContain("47.0")
                .doesNotContain("traor").doesNotContain("eloïse").doesNotContain("éloïse").doesNotContain(other.getId().toString())
                .doesNotContain("recipient").doesNotContain("sender").doesNotContain("+225");
    }

    @Test
    void carrier_trip_detail_of_other_trip_404() {
        storesOn();
        UserEntity someoneElse = user("autre", false);
        carriedBy(trip, someoneElse.getId());

        assertThatThrownBy(() -> service.assignedTrip(carrier.getId(), trip.getId()))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(e.getErrorCode()).isEqualTo("announcement-not-found");
                });
        assertThatThrownBy(() -> service.assignedTrip(carrier.getId(), UUID.randomUUID()))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        verify(bids, never()).findByAnnouncementIdAndStatusIn(any(), any());
    }

    @Test
    void carrier_trip_detail_of_finished_trip_404_like_the_list() {
        storesOn();
        carriedBy(trip, carrier.getId());
        trip.setStatus(AnnouncementStatus.COMPLETED);

        assertThatThrownBy(() -> service.assignedTrip(carrier.getId(), trip.getId()))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void carrier_trip_detail_404_when_stores_flag_off() {
        carriedBy(trip, carrier.getId());

        assertThatThrownBy(() -> service.assignedTrip(carrier.getId(), trip.getId()))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void carrier_trip_detail_without_stores_and_without_parcels() {
        storesOn();
        carriedBy(trip, carrier.getId());
        when(bids.findByAnnouncementIdAndStatusIn(eq(trip.getId()), any())).thenReturn(List.of());

        com.yadony.api.company.dto.AssignedTripDetailResponse detail =
                service.assignedTrip(carrier.getId(), trip.getId());

        assertThat(detail.parcels()).isEmpty();
        assertThat(detail.parcelCount()).isZero();
        assertThat(detail.totalWeightKg()).isEqualByComparingTo("0");
        assertThat(detail.departureStore()).isNull();
        assertThat(detail.arrivalStore()).isNull();
    }

    @Test
    void delivery_area_is_the_district_of_the_label_else_the_trip_city() {
        assertThat(CarrierAssignmentService.deliveryArea("Rue des Jardins, Cocody", "Abidjan")).isEqualTo("Cocody");
        assertThat(CarrierAssignmentService.deliveryArea("Cocody, Abidjan, Côte d'Ivoire", "Abidjan"))
                .isEqualTo("Cocody");
        assertThat(CarrierAssignmentService.deliveryArea("Riviera 2, Cocody, Abidjan", "abidjan"))
                .isEqualTo("Cocody");
        assertThat(CarrierAssignmentService.deliveryArea("Plateau", "Abidjan")).isEqualTo("Plateau");
        // Rue avec numéro, code postal : rien d'exploitable, la ville du trajet.
        assertThat(CarrierAssignmentService.deliveryArea("12 rue Marcadet, 75018 Paris", "Paris")).isEqualTo("Paris");
        assertThat(CarrierAssignmentService.deliveryArea("Thiès", "Thiès")).isEqualTo("Thiès");
        assertThat(CarrierAssignmentService.deliveryArea(null, "Dakar")).isEqualTo("Dakar");
        assertThat(CarrierAssignmentService.deliveryArea("  ", "Dakar")).isEqualTo("Dakar");
        assertThat(CarrierAssignmentService.deliveryArea("Lot 4 bis, Zone 3, Marcory, Abidjan", "Abidjan"))
                .isEqualTo("Marcory");
        assertThat(CarrierAssignmentService.deliveryArea("Avenue de la République du Sénégal prolongée", "Dakar"))
                .isEqualTo("Dakar");
    }
}
