package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.cancellation.events.TripCancelledEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.TransportMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les notifications du porteur sont envoyées après validation, dans une transaction à elles : la ligne
 * {@code notifications} doit réellement exister (une transaction en lecture seule la perdrait en silence).
 */
@SpringBootTest
@ActiveProfiles("test")
class CarrierNotificationsIntegrationTest {

    @Autowired UserRepository userRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired CarrierAssignmentService service;
    @Autowired ApplicationEventPublisher events;
    @Autowired TransactionTemplate tx;
    @org.springframework.boot.test.mock.mockito.SpyBean UserRepository spyUsers;

    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    private UserEntity company;
    private UserEntity carrier;

    @org.springframework.beans.factory.annotation.Autowired org.springframework.jdbc.core.JdbcTemplate cleanupJdbc;

    @org.junit.jupiter.api.AfterEach
    void wipeCompanyRows() {
        com.yadony.api.common.CompanyTestData.wipe(cleanupJdbc);
    }

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.doAnswer(inv -> spyUsers.findById(inv.getArgument(0)))
                .when(spyUsers).findByIdForUpdate(org.mockito.ArgumentMatchers.any());
        clearNotifications();
        bidRepository.deleteAll();
        announcementRepository.deleteAll();
        memberRepository.deleteAll();
        userRepository.deleteAll();
        UserEntity co = base("uid-cni-co", "cnicompany");
        co.setGpPro(true);
        co.setBusinessName("Acme Transit");
        co.setBusinessCountry("FR");
        company = userRepository.save(co);
        carrier = userRepository.save(base("uid-cni-tr", "cnicarrier"));
        CompanyMemberEntity link = new CompanyMemberEntity(company.getId(), carrier.getId(), OffsetDateTime.now());
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        memberRepository.save(link);
    }

    /** SQL direct : d'autres tests laissent des lignes que l'entité ne sait pas relire. */
    private void clearNotifications() {
        jdbc.update("DELETE FROM notifications");
    }

    private static UserEntity base(String uid, String username) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setUsername(username);
        u.setFirstName("Prénom");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(new HashSet<>(Set.of(Role.TRAVELER)));
        u.setKycStatus(KycStatus.VERIFIED);
        return u;
    }

    private AnnouncementEntity trip(UUID creatorId, AnnouncementStatus status) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(creatorId);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(LocalDate.now().plusDays(10));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Gare de Lyon");
        a.setPickupLat(new BigDecimal("48.844000"));
        a.setPickupLng(new BigDecimal("2.374000"));
        a.setDeliveryAddressLabel("Plateau");
        a.setDeliveryLat(new BigDecimal("5.320000"));
        a.setDeliveryLng(new BigDecimal("-4.020000"));
        a.setAvailableKg(new BigDecimal("20.00"));
        a.setTotalKg(new BigDecimal("20.00"));
        a.setPricePerKg(new BigDecimal("8.00"));
        a.setCurrency("EUR");
        a.setTimezone("Europe/Paris");
        a.setStatus(status);
        return announcementRepository.saveAndFlush(a);
    }

    /** Lecture SQL : sous H2 la colonne JSON {@code data} ne se relit pas par l'entité ; seule la ligne compte ici. */
    private List<String> typesFor(UUID userId) {
        return jdbc.queryForList("SELECT type FROM notifications WHERE user_id = ? ORDER BY created_at", String.class,
                userId);
    }

    private TripCancelledEvent cancelled(AnnouncementEntity a) {
        return new TripCancelledEvent(a.getId(), company.getId(), List.of(), "x", List.of());
    }

    @Test
    void assignment_persists_the_carrier_notification_row() {
        AnnouncementEntity a = trip(company.getId(), AnnouncementStatus.ACTIVE);

        service.assign(a.getId(), company.getId(), carrier.getId());

        assertThat(typesFor(carrier.getId())).containsExactly("CARRIER_ASSIGNED");
    }

    @Test
    void removal_persists_the_carrier_notification_row() {
        AnnouncementEntity a = trip(company.getId(), AnnouncementStatus.ACTIVE);
        service.assign(a.getId(), company.getId(), carrier.getId());

        service.assign(a.getId(), company.getId(), null);

        assertThat(typesFor(carrier.getId())).contains("CARRIER_REMOVED");
    }

    @Test
    void cancelled_trip_persists_the_carrier_notification_row() {
        AnnouncementEntity a = trip(company.getId(), AnnouncementStatus.ACTIVE);
        service.assign(a.getId(), company.getId(), carrier.getId());
        clearNotifications();
        a = announcementRepository.findById(a.getId()).orElseThrow();
        a.setStatus(AnnouncementStatus.CANCELLED);
        announcementRepository.saveAndFlush(a);
        AnnouncementEntity cancelledTrip = a;

        tx.executeWithoutResult(s -> events.publishEvent(cancelled(cancelledTrip)));

        assertThat(typesFor(carrier.getId())).containsExactly("CARRIER_TRIP_CANCELLED");
    }

    @Test
    void single_parcel_cancellation_on_a_live_trip_does_not_tell_the_carrier_the_trip_is_cancelled() {
        AnnouncementEntity a = trip(company.getId(), AnnouncementStatus.ACTIVE);
        service.assign(a.getId(), company.getId(), carrier.getId());
        clearNotifications();

        tx.executeWithoutResult(s -> events.publishEvent(cancelled(a)));

        assertThat(typesFor(carrier.getId())).isEmpty();
    }

    @Test
    void reminder_query_only_returns_company_trips_without_carrier() {
        UserEntity individual = userRepository.save(base("uid-cni-ind", "cniindividual"));
        AnnouncementEntity companyTrip = trip(company.getId(), AnnouncementStatus.ACTIVE);
        trip(individual.getId(), AnnouncementStatus.ACTIVE);
        AnnouncementEntity carried = trip(company.getId(), AnnouncementStatus.ACTIVE);
        service.assign(carried.getId(), company.getId(), carrier.getId());

        List<AnnouncementEntity> found = announcementRepository.findCompanyTripsWithoutCarrierDepartingBetween(
                LocalDate.now(), LocalDate.now().plusDays(30));

        assertThat(found).extracting(AnnouncementEntity::getId).containsExactly(companyTrip.getId());
    }
}
