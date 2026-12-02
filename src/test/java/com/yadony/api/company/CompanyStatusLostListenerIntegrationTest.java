package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.events.CompanyStatusLostEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.travelerstatus.PublishingLimitGate;
import com.yadony.api.travelerstatus.WeeklyTripCapService;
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
import java.time.OffsetDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Câblage réel du listener (AFTER_COMMIT, transaction à part en écriture) : la ligne {@code notifications} doit
 * exister, et rien d'autre ne change (équipe, porteurs, trajets).
 */
@SpringBootTest
@ActiveProfiles("test")
class CompanyStatusLostListenerIntegrationTest {

    @Autowired UserRepository userRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired CompanyMemberService members;
    @Autowired CarrierAssignmentService carriers;
    @Autowired WeeklyTripCapService weeklyCap;
    @Autowired PublishingLimitGate gate;
    @Autowired ApplicationEventPublisher events;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @SpyBean UserRepository spyUsers;

    private UserEntity company;
    private UserEntity carrierOngoing;
    private UserEntity carrierDeparted;
    private UserEntity otherCarrier;
    private AnnouncementEntity upcoming;
    private AnnouncementEntity departed;
    private AnnouncementEntity otherCompanyTrip;

    @org.springframework.beans.factory.annotation.Autowired org.springframework.jdbc.core.JdbcTemplate cleanupJdbc;

    @org.junit.jupiter.api.AfterEach
    void wipeCompanyRows() {
        com.yadony.api.common.CompanyTestData.wipe(cleanupJdbc);
    }

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.doAnswer(inv -> spyUsers.findById(inv.getArgument(0)))
                .when(spyUsers).findByIdForUpdate(org.mockito.ArgumentMatchers.any());
        jdbc.update("DELETE FROM notifications");
        jdbc.update("DELETE FROM audit_log WHERE action = 'COMPANY_STATUS_LOST'");
        bidRepository.deleteAll();
        announcementRepository.deleteAll();
        memberRepository.deleteAll();
        userRepository.deleteAll();
        company = userRepository.save(company("uid-csl-co", "cslcompany"));
        UserEntity otherCompany = userRepository.save(company("uid-csl-oc", "cslother"));
        carrierOngoing = userRepository.save(person("uid-csl-a", "cslcarriera"));
        carrierDeparted = userRepository.save(person("uid-csl-b", "cslcarrierb"));
        otherCarrier = userRepository.save(person("uid-csl-c", "cslcarrierc"));
        for (UserEntity m : List.of(carrierOngoing, carrierDeparted)) {
            CompanyMemberEntity link = new CompanyMemberEntity(company.getId(), m.getId(), OffsetDateTime.now());
            link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
            memberRepository.save(link);
        }
        upcoming = trip(company.getId(), carrierOngoing.getId(), AnnouncementStatus.ACTIVE, false);
        departed = trip(company.getId(), carrierDeparted.getId(), AnnouncementStatus.IN_PROGRESS, true);
        trip(company.getId(), carrierDeparted.getId(), AnnouncementStatus.CANCELLED, false);
        otherCompanyTrip = trip(otherCompany.getId(), otherCarrier.getId(), AnnouncementStatus.ACTIVE, false);
    }

    private static UserEntity person(String uid, String username) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setUsername(username);
        u.setFirstName("Prénom");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(new HashSet<>(Set.of(Role.TRAVELER)));
        u.setKycStatus(KycStatus.VERIFIED);
        return u;
    }

    private static UserEntity company(String uid, String username) {
        UserEntity u = person(uid, username);
        u.setGpPro(true);
        u.setBusinessName("Acme Transit");
        u.setBusinessCountry("FR");
        return u;
    }

    private AnnouncementEntity trip(UUID creatorId, UUID carrierId, AnnouncementStatus status, boolean departed) {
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
        if (departed) {
            a.setDepartedAt(OffsetDateTime.now().minusHours(1));
        }
        AnnouncementEntity saved = announcementRepository.saveAndFlush(a);
        tx.executeWithoutResult(t -> announcementRepository.assignCarrier(saved.getId(), carrierId));
        return announcementRepository.findById(saved.getId()).orElseThrow();
    }

    /** L'identité de société effacée, puis l'événement publié dans une transaction validée, comme à la révocation. */
    private void loseStatus() {
        tx.executeWithoutResult(s -> {
            UserEntity u = userRepository.findById(company.getId()).orElseThrow();
            u.setGpPro(false);
            u.setBusinessName(null);
            u.setBusinessCountry(null);
            userRepository.save(u);
            events.publishEvent(new CompanyStatusLostEvent(company.getId()));
        });
    }

    private List<String> typesFor(UUID userId) {
        return jdbc.queryForList("SELECT type FROM notifications WHERE user_id = ? ORDER BY created_at",
                String.class, userId);
    }

    @Test
    void company_and_active_carriers_are_notified() {
        loseStatus();

        assertThat(typesFor(company.getId())).containsExactly("COMPANY_STATUS_LOST");
        assertThat(typesFor(carrierOngoing.getId())).containsExactly("CARRIER_COMPANY_STATUS_LOST");
        assertThat(typesFor(carrierDeparted.getId())).isEmpty();
        assertThat(typesFor(otherCarrier.getId())).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'COMPANY_STATUS_LOST' "
                + "AND entity_id = ?", Integer.class, company.getId())).isEqualTo(1);
    }

    @Test
    void members_are_kept_as_dormant_links() {
        loseStatus();

        List<CompanyMemberEntity> links = memberRepository.findAll();
        assertThat(links).hasSize(2).allSatisfy(l -> {
            assertThat(l.getCompanyId()).isEqualTo(company.getId());
            assertThat(l.getStatus()).isEqualTo(CompanyMemberStatus.ACCEPTED);
        });
    }

    @Test
    void ongoing_trips_keep_their_carrier_and_complete() {
        loseStatus();

        assertThat(announcementRepository.findById(upcoming.getId()).orElseThrow().getCarrierId())
                .isEqualTo(carrierOngoing.getId());
        AnnouncementEntity ongoing = announcementRepository.findById(departed.getId()).orElseThrow();
        assertThat(ongoing.getCarrierId()).isEqualTo(carrierDeparted.getId());
        assertThat(ongoing.getStatus()).isEqualTo(AnnouncementStatus.IN_PROGRESS);
        assertThat(announcementRepository.findById(upcoming.getId()).orElseThrow().getStatus())
                .isEqualTo(AnnouncementStatus.ACTIVE);
        assertThat(announcementRepository.findById(otherCompanyTrip.getId()).orElseThrow().getCarrierId())
                .isEqualTo(otherCarrier.getId());
    }

    @Test
    void new_trips_are_capped_again() {
        UserEntity before = userRepository.findById(company.getId()).orElseThrow();
        assertThat(weeklyCap.appliesTo(before)).isFalse();

        loseStatus();

        UserEntity former = userRepository.findById(company.getId()).orElseThrow();
        assertThat(weeklyCap.appliesTo(former)).isTrue();
        LocalDate monday = LocalDate.now().plusWeeks(6).with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
        List<LocalDate> fourInOneWeek = List.of(monday, monday.plusDays(1), monday.plusDays(2), monday.plusDays(3));
        assertThat(weeklyCap.firstFullWeek(former, fourInOneWeek)).isPresent();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> gate.assertWeeklyRoom(former, fourInOneWeek)))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("weekly-limit-reached"));
    }

    @Test
    void inviting_or_assigning_is_refused_after_loss() {
        loseStatus();

        assertThatThrownBy(() -> members.invite(company.getId(), "cslcarrierc", null, null))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> {
                            assertThat(e.getStatus().value()).isEqualTo(403);
                            assertThat(e.getErrorCode()).isEqualTo("company-required");
                        });
        assertThatThrownBy(() -> carriers.assign(upcoming.getId(), company.getId(), carrierDeparted.getId()))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus().value()).isEqualTo(403);
                    assertThat(e.getErrorCode()).isEqualTo("not-a-company");
                });

        // Retirer un porteur reste permis : l'ancienne société reprend son trajet.
        carriers.assign(upcoming.getId(), company.getId(), null);
        assertThat(announcementRepository.findById(upcoming.getId()).orElseThrow().getCarrierId()).isNull();
    }
}
