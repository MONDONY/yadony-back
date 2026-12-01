package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.tracking.TrackingEventEntity;
import com.yadony.api.tracking.TrackingEventRepository;
import com.yadony.api.tracking.TrackingEventType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Activités d'un membre (écran 11, {@code GET /company/members/{linkId}/activity}) : les étapes qu'il a faites sur les
 * trajets de la société du lien, sans nom de client, téléphone ni montant.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class MemberActivityIntegrationTest {

    private static final String COMPANY_UID = "uid-activity-co";
    private static final String OTHER_CO_UID = "uid-activity-co2";
    private static final String PHONE = "+2250707070707";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired StoreRepository storeRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired TrackingEventRepository trackingEventRepository;
    @Autowired JdbcTemplate jdbc;

    private UserEntity company;
    private UserEntity otherCompany;
    private UserEntity keeper;
    private StoreEntity paris;
    private CompanyMemberEntity keeperLink;
    private BidEntity first;
    private BidEntity second;

    @BeforeEach
    void setUp() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
        company = userRepository.save(user(COMPANY_UID, "actco", "Acme"));
        otherCompany = userRepository.save(user(OTHER_CO_UID, "actco2", "Globex"));
        keeper = userRepository.save(user("uid-activity-kp", "actkeeper", null));
        UserEntity sender = userRepository.save(user("uid-activity-snd", "actsender", null));
        paris = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Magasin de Paris 18e",
                "12 rue Marcadet", "Paris", "FR", new BigDecimal("48.891200"), new BigDecimal("2.345600"),
                "+33142000000", "Europe/Paris", "{}"));
        keeperLink = new CompanyMemberEntity(company.getId(), keeper.getId(), OffsetDateTime.now(),
                CompanyMemberRole.STOREKEEPER, paris.getId());
        keeperLink.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        keeperLink = memberRepository.saveAndFlush(keeperLink);

        AnnouncementEntity trip = trip(company, paris.getId());
        first = bid(trip, sender, "DNY000000101");
        second = bid(trip, sender, "DNY000000102");
        event(first, TrackingEventType.DEPART, keeper.getId(), paris.getId(), LocalDateTime.now().minusHours(3));
        event(second, TrackingEventType.DEPART, keeper.getId(), paris.getId(), LocalDateTime.now().minusHours(2));
        event(first, TrackingEventType.TRANSIT, keeper.getId(), paris.getId(), LocalDateTime.now().minusHours(1));
        // Étape faite par quelqu'un d'autre : jamais listée.
        event(second, TrackingEventType.TRANSIT, company.getId(), paris.getId(), LocalDateTime.now().minusMinutes(30));
        // Le même magasinier sur le trajet d'une autre société : jamais listé pour Acme.
        AnnouncementEntity foreign = trip(otherCompany, null);
        BidEntity foreignBid = bid(foreign, sender, "DNY000000199");
        event(foreignBid, TrackingEventType.DEPART, keeper.getId(), null, LocalDateTime.now().minusMinutes(10));
    }

    @AfterEach
    void wipe() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
    }

    @Test
    void company_sees_steps_of_its_member_newest_first_without_client_data() throws Exception {
        String body = mockMvc.perform(get("/company/members/" + keeperLink.getId() + "/activity").with(as(COMPANY_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.content[0].trackingNumber").value("DNY000000101"))
                .andExpect(jsonPath("$.content[0].step").value("TRANSIT"))
                .andExpect(jsonPath("$.content[0].stepLabel").value("En route"))
                .andExpect(jsonPath("$.content[1].trackingNumber").value("DNY000000102"))
                .andExpect(jsonPath("$.content[1].step").value("DEPART"))
                .andExpect(jsonPath("$.content[1].stepLabel").value("Au magasin · Magasin de Paris 18e"))
                .andExpect(jsonPath("$.content[1].storeName").value("Magasin de Paris 18e"))
                .andExpect(jsonPath("$.content[2].bidId").value(first.getId().toString()))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain("DNY000000199").doesNotContain(PHONE).doesNotContain("Aminata")
                .doesNotContain("42.00").doesNotContain("+33142000000");
    }

    @Test
    void page_size_is_capped_at_100() throws Exception {
        mockMvc.perform(get("/company/members/" + keeperLink.getId() + "/activity?page=0&size=500")
                        .with(as(COMPANY_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size").value(100));
        mockMvc.perform(get("/company/members/" + keeperLink.getId() + "/activity?page=1&size=2")
                        .with(as(COMPANY_UID)))
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.last").value(true));
    }

    @Test
    void other_company_and_unknown_link_get_404() throws Exception {
        mockMvc.perform(get("/company/members/" + keeperLink.getId() + "/activity").with(as(OTHER_CO_UID)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/company/members/" + UUID.randomUUID() + "/activity").with(as(COMPANY_UID)))
                .andExpect(status().isNotFound());
        // le membre lui-même n'est pas la société du lien
        mockMvc.perform(get("/company/members/" + keeperLink.getId() + "/activity").with(as("uid-activity-kp")))
                .andExpect(status().isNotFound());
    }

    @Test
    void member_of_another_company_does_not_appear() throws Exception {
        // Globex a aussi ce magasinier dans son équipe (lien voyageur) : elle ne voit que ses propres trajets.
        CompanyMemberEntity globexLink = new CompanyMemberEntity(otherCompany.getId(), keeper.getId(),
                OffsetDateTime.now());
        globexLink.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        globexLink = memberRepository.saveAndFlush(globexLink);

        String body = mockMvc.perform(get("/company/members/" + globexLink.getId() + "/activity")
                        .with(as(OTHER_CO_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].trackingNumber").value("DNY000000199"))
                .andExpect(jsonPath("$.content[0].stepLabel").value("Colis remis au voyageur"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("DNY000000101").doesNotContain("DNY000000102");
    }

    private AnnouncementEntity trip(UserEntity creator, UUID departureStoreId) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(creator.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(LocalDate.now().plusDays(5));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("12 rue Marcadet");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Rue des Jardins");
        a.setDeliveryLat(new BigDecimal("5.350000"));
        a.setDeliveryLng(new BigDecimal("-3.990000"));
        a.setAvailableKg(new BigDecimal("30.00"));
        a.setTotalKg(new BigDecimal("30.00"));
        a.setPricePerKg(new BigDecimal("8.00"));
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setDepartureStoreId(departureStoreId);
        return announcementRepository.saveAndFlush(a);
    }

    private BidEntity bid(AnnouncementEntity a, UserEntity sender, String number) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(a.getId());
        bid.setSenderId(sender.getId());
        bid.setRecipientName("Aminata Traoré");
        bid.setRecipientPhone(PHONE);
        bid.setDescription("Tissus wax");
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setNegotiatedNetEur(new BigDecimal("42.00"));
        bid.setStatus(BidStatus.IN_TRANSIT);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber(number);
        return bidRepository.saveAndFlush(bid);
    }

    private void event(BidEntity bid, TrackingEventType type, UUID actor, UUID store, LocalDateTime at) {
        TrackingEventEntity e = new TrackingEventEntity();
        e.setBidId(bid.getId());
        e.setEventType(type);
        e.setScannedAt(at);
        e.setActorId(actor);
        e.setStoreId(store);
        trackingEventRepository.saveAndFlush(e);
    }

    private static UserEntity user(String uid, String username, String businessName) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setUsername(username);
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        if (businessName != null) {
            u.setGpPro(true);
            u.setBusinessName(businessName);
            u.setBusinessCountry("FR");
        }
        return u;
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }
}
