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
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.tracking.TrackingEventEntity;
import com.yadony.api.tracking.TrackingEventRepository;
import com.yadony.api.tracking.TrackingEventType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class CarrierControllerIntegrationTest {

    private static final String COMPANY_UID = "uid-carrier-co";
    private static final String CARRIER_UID = "uid-carrier-tr";
    private static final String OTHER_UID = "uid-carrier-other";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired StoreRepository storeRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired org.springframework.cache.CacheManager cacheManager;
    @Autowired TrackingEventRepository trackingEventRepository;
    @org.springframework.boot.test.mock.mockito.SpyBean UserRepository spyUsers;

    private UserEntity company;
    private UserEntity carrier;
    private UserEntity other;

    @org.springframework.beans.factory.annotation.Autowired org.springframework.jdbc.core.JdbcTemplate cleanupJdbc;

    @org.junit.jupiter.api.AfterEach
    void wipeCompanyRows() {
        com.yadony.api.common.CompanyTestData.wipe(cleanupJdbc);
    }

    @BeforeEach
    void setUp() {
        // H2 ne connaît pas « FOR NO KEY UPDATE » (verrou de la ligne société) : lecture simple à la place.
        org.mockito.Mockito.doAnswer(inv -> spyUsers.findById(inv.getArgument(0)))
                .when(spyUsers).findByIdForUpdate(org.mockito.ArgumentMatchers.any());
        trackingEventRepository.deleteAll();
        bidRepository.deleteAll();
        announcementRepository.deleteAll();
        memberRepository.deleteAll();
        userRepository.deleteAll();
        UserEntity co = base(COMPANY_UID, "crcompany");
        co.setGpPro(true);
        co.setBusinessName("Acme Transit");
        co.setBusinessCountry("FR");
        company = userRepository.save(co);
        carrier = userRepository.save(base(CARRIER_UID, "crcarrier"));
        other = userRepository.save(base(OTHER_UID, "crother"));
        CompanyMemberEntity link = new CompanyMemberEntity(company.getId(), carrier.getId(), OffsetDateTime.now());
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        memberRepository.save(link);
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

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(
                uid, null, List.of(new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private AnnouncementEntity trip(UUID creatorId) {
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
        a.setStatus(AnnouncementStatus.ACTIVE);
        return announcementRepository.saveAndFlush(a);
    }

    private void remit(AnnouncementEntity a) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(a.getId());
        bid.setSenderId(other.getId());
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setCurrency("EUR");
        bid.setPaymentMethod(PaymentMethod.CASH);
        bid.setStatus(BidStatus.HANDED_OVER);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        BidEntity saved = bidRepository.saveAndFlush(bid);
        TrackingEventEntity depart = new TrackingEventEntity();
        depart.setBidId(saved.getId());
        depart.setEventType(TrackingEventType.DEPART);
        depart.setScannedAt(LocalDateTime.now().minusHours(1));
        trackingEventRepository.saveAndFlush(depart);
    }

    private UUID carrierIdOf(AnnouncementEntity a) {
        return announcementRepository.findById(a.getId()).orElseThrow().getCarrierId();
    }

    private static String body(UUID carrierId) {
        return carrierId == null ? "{\"carrierId\":null}" : "{\"carrierId\":\"" + carrierId + "\"}";
    }

    @Test
    void carrier_must_be_traveler_link_a_storekeeper_alone_is_refused_422() throws Exception {
        // Le lien voyageur du setUp est remplacé par un lien MAGASINIER accepté : il n'ouvre pas le droit de porter.
        memberRepository.deleteAll();
        StoreEntity store = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Paris 18e",
                "12 rue Marcadet", "Paris", "FR", new BigDecimal("48.891200"), new BigDecimal("2.345600"), null,
                "Europe/Paris", "{}"));
        CompanyMemberEntity keeper = new CompanyMemberEntity(company.getId(), carrier.getId(), OffsetDateTime.now(),
                CompanyMemberRole.STOREKEEPER, store.getId());
        keeper.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        memberRepository.saveAndFlush(keeper);
        AnnouncementEntity a = trip(company.getId());

        mockMvc.perform(put("/announcements/" + a.getId() + "/carrier").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(body(carrier.getId())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("carrier-not-member"));
        assertThat(carrierIdOf(a)).isNull();

        // Avec en plus un lien voyageur accepté, la même personne peut porter.
        CompanyMemberEntity traveler = new CompanyMemberEntity(company.getId(), carrier.getId(), OffsetDateTime.now());
        traveler.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        memberRepository.saveAndFlush(traveler);
        mockMvc.perform(put("/announcements/" + a.getId() + "/carrier").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(body(carrier.getId())))
                .andExpect(status().isNoContent());
        assertThat(carrierIdOf(a)).isEqualTo(carrier.getId());
    }

    @Test
    void sansJeton_401() throws Exception {
        mockMvc.perform(put("/announcements/" + UUID.randomUUID() + "/carrier")
                        .contentType(MediaType.APPLICATION_JSON).content(body(null)))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/me/carrier-assignments")).andExpect(status().isUnauthorized());
    }

    @Test
    void societe_associe_puis_porteur_voit_son_trajet_sans_telephone_puis_retrait() throws Exception {
        AnnouncementEntity a = trip(company.getId());

        mockMvc.perform(put("/announcements/" + a.getId() + "/carrier").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(body(carrier.getId())))
                .andExpect(status().isNoContent());
        assertThat(carrierIdOf(a)).isEqualTo(carrier.getId());
        assertThat(announcementRepository.findById(a.getId()).orElseThrow().getTravelerId())
                .isEqualTo(company.getId());

        String mine = mockMvc.perform(get("/me/carrier-assignments").with(as(CARRIER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].announcementId").value(a.getId().toString()))
                .andExpect(jsonPath("$[0].companyName").value("Acme Transit"))
                .andReturn().getResponse().getContentAsString();
        assertThat(mine.toLowerCase()).doesNotContain("phone");

        String detail = mockMvc.perform(get("/announcements/" + a.getId()).with(as(OTHER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.carrierState").value("ASSIGNED"))
                .andExpect(jsonPath("$.carrier.id").value(carrier.getId().toString()))
                .andExpect(jsonPath("$.carrier.displayName").exists())
                .andExpect(jsonPath("$.carrier.username").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(detail.toLowerCase()).doesNotContain("phone");

        mockMvc.perform(put("/announcements/" + a.getId() + "/carrier").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(body(null)))
                .andExpect(status().isNoContent());
        assertThat(carrierIdOf(a)).isNull();
        mockMvc.perform(get("/announcements/" + a.getId()).with(as(OTHER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.carrierState").value("PENDING"))
                .andExpect(jsonPath("$.carrier").doesNotExist());
        mockMvc.perform(get("/me/carrier-assignments").with(as(CARRIER_UID)))
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void nonCreateur_403() throws Exception {
        AnnouncementEntity a = trip(company.getId());

        mockMvc.perform(put("/announcements/" + a.getId() + "/carrier").with(as(OTHER_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(body(carrier.getId())))
                .andExpect(status().isForbidden());
        assertThat(carrierIdOf(a)).isNull();
    }

    @Test
    void nonMembre_422() throws Exception {
        AnnouncementEntity a = trip(company.getId());

        mockMvc.perform(put("/announcements/" + a.getId() + "/carrier").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(body(other.getId())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("carrier-not-member"));
    }

    @Test
    void remise_scannee_fige_le_porteur_409() throws Exception {
        AnnouncementEntity a = trip(company.getId());
        mockMvc.perform(put("/announcements/" + a.getId() + "/carrier").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(body(carrier.getId())))
                .andExpect(status().isNoContent());
        remit(a);

        mockMvc.perform(put("/announcements/" + a.getId() + "/carrier").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(body(null)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("carrier-locked-parcel-remitted"));
        assertThat(carrierIdOf(a)).isEqualTo(carrier.getId());
    }

    @Test
    void retrait_du_membre_detache_ses_trajets_sans_remise() throws Exception {
        AnnouncementEntity free = trip(company.getId());
        AnnouncementEntity remitted = trip(company.getId());
        for (AnnouncementEntity a : List.of(free, remitted)) {
            mockMvc.perform(put("/announcements/" + a.getId() + "/carrier").with(as(COMPANY_UID))
                            .contentType(MediaType.APPLICATION_JSON).content(body(carrier.getId())))
                    .andExpect(status().isNoContent());
        }
        remit(remitted);
        UUID linkId = memberRepository.findAll().get(0).getId();

        mockMvc.perform(post("/company/memberships/" + linkId + "/leave").with(as(CARRIER_UID)))
                .andExpect(status().isNoContent());

        assertThat(carrierIdOf(free)).isNull();
        assertThat(carrierIdOf(remitted)).isEqualTo(carrier.getId());
    }

    @Test
    void recherche_montre_le_porteur_sans_pseudo_ni_telephone() throws Exception {
        AnnouncementEntity a = trip(company.getId());
        mockMvc.perform(put("/announcements/" + a.getId() + "/carrier").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(body(carrier.getId())))
                .andExpect(status().isNoContent());
        var cache = cacheManager.getCache("announcements-search");
        if (cache != null) {
            cache.clear();
        }

        String json = mockMvc.perform(get("/announcements").param("size", "50").with(as(OTHER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].carrierState").value("ASSIGNED"))
                .andExpect(jsonPath("$.content[0].carrier.id").value(carrier.getId().toString()))
                .andExpect(jsonPath("$.content[0].carrier.username").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(json.toLowerCase()).doesNotContain("crcarrier").doesNotContain("phone");
    }

    @Test
    void trajet_ordinaire_sans_champ_porteur() throws Exception {
        AnnouncementEntity a = trip(other.getId());

        mockMvc.perform(get("/announcements/" + a.getId()).with(as(COMPANY_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.carrierState").doesNotExist())
                .andExpect(jsonPath("$.carrier").doesNotExist());
    }

    @Test
    void creation_avec_porteur() throws Exception {
        String date = LocalDate.now().plusDays(10).toString();
        String json = """
            {
              "departureCity": "Paris",
              "arrivalCity": "Abidjan",
              "departureDate": "%s",
              "departureTime": "10:00",
              "availableKg": 10,
              "pricePerKg": 5,
              "transportMode": "PLANE",
              "currency": "EUR",
              "acceptedPaymentMethods": ["CASH"],
              "pickupAddress": {"label": "CDG", "lat": 49.009, "lng": 2.547},
              "deliveryAddress": {"label": "Abidjan", "lat": 5.32, "lng": -4.02},
              "handoverDeadline": "%sT07:30:00",
              "carrierId": "%s"
            }
            """.formatted(date, date, carrier.getId());

        mockMvc.perform(post("/announcements").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated());

        assertThat(announcementRepository.findAll()).singleElement()
                .satisfies(a -> assertThat(a.getCarrierId()).isEqualTo(carrier.getId()));
    }

    @Test
    void creation_avec_un_non_membre_ne_cree_rien() throws Exception {
        String date = LocalDate.now().plusDays(10).toString();
        String json = """
            {
              "departureCity": "Paris",
              "arrivalCity": "Abidjan",
              "departureDate": "%s",
              "departureTime": "10:00",
              "availableKg": 10,
              "pricePerKg": 5,
              "transportMode": "PLANE",
              "currency": "EUR",
              "acceptedPaymentMethods": ["CASH"],
              "pickupAddress": {"label": "CDG", "lat": 49.009, "lng": 2.547},
              "deliveryAddress": {"label": "Abidjan", "lat": 5.32, "lng": -4.02},
              "handoverDeadline": "%sT07:30:00",
              "carrierId": "%s"
            }
            """.formatted(date, date, other.getId());

        mockMvc.perform(post("/announcements").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("carrier-not-member"));

        assertThat(announcementRepository.count()).isZero();
    }
}
