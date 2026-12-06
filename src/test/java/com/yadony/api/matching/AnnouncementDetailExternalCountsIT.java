package com.yadony.api.matching;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.CompanyTestData;
import com.yadony.api.externalparcels.ExternalParcelEntity;
import com.yadony.api.externalparcels.ExternalParcelRepository;
import com.yadony.api.externalparcels.ExternalParcelStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Compteurs des colis hors Yadony sur la fiche du trajet ({@code externalParcelCount}, {@code externalParcelKg}) :
 * servis à l'équipe du trajet seulement (ici le créateur), drapeau
 * {@code yadony.external-parcels.enabled} allumé ; absents du JSON pour un visiteur et quand le drapeau est éteint.
 * Les colis annulés ou rendus à l'expéditeur ne comptent pas, les colis livrés comptent (ils ont voyagé).
 */
@SpringBootTest(properties = "yadony.external-parcels.enabled=true")
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AnnouncementDetailExternalCountsIT {

    private static final String OWNER_UID = "uid-extcounts-owner";
    private static final String VISITOR_UID = "uid-extcounts-visitor";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired ExternalParcelRepository parcels;
    @Autowired JdbcTemplate jdbc;

    private UserEntity owner;
    private AnnouncementEntity trip;

    @BeforeEach
    void setUp() {
        CompanyTestData.wipe(jdbc);
        owner = persistUser(OWNER_UID, "extcountsowner");
        persistUser(VISITOR_UID, "extcountsvisitor");
        trip = persistTrip(owner);
    }

    @AfterEach
    void wipe() {
        CompanyTestData.wipe(jdbc);
    }

    @Test
    void detail_ofOwner_includesExternalCountAndKg() throws Exception {
        parcel(trip, "DON-CNT00001", "2.50", ExternalParcelStatus.AT_DEPARTURE_STORE);
        parcel(trip, "DON-CNT00002", "3.00", ExternalParcelStatus.WITH_TRAVELER);
        parcel(trip, "DON-CNT00003", "1.25", ExternalParcelStatus.DELIVERED);
        // Annulé ou rendu à l'expéditeur : ne compte plus. Autre trajet : jamais ici.
        parcel(trip, "DON-CNT00004", "9.00", ExternalParcelStatus.CANCELLED);
        parcel(trip, "DON-CNT00005", "9.00", ExternalParcelStatus.RETURNED);
        parcel(persistTrip(owner), "DON-CNT00006", "9.00", ExternalParcelStatus.WITH_TRAVELER);

        mockMvc.perform(get("/announcements/{id}", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.externalParcelCount").value(3))
                .andExpect(jsonPath("$.externalParcelKg").value(6.75));
    }

    @Test
    void detail_ofOwnerWithoutExternalParcel_showsZero() throws Exception {
        mockMvc.perform(get("/announcements/{id}", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.externalParcelCount").value(0))
                .andExpect(jsonPath("$.externalParcelKg").value(0));
    }

    @Test
    void detail_ofPublicVisitor_hasNullExternalFields() throws Exception {
        parcel(trip, "DON-CNT00010", "2.50", ExternalParcelStatus.WITH_TRAVELER);

        mockMvc.perform(get("/announcements/{id}", trip.getId()).with(as(VISITOR_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(trip.getId().toString()))
                .andExpect(jsonPath("$.externalParcelCount").doesNotExist())
                .andExpect(jsonPath("$.externalParcelKg").doesNotExist());
    }

    @Test
    void detail_ofCarrier_includesExternalCountAndKg() throws Exception {
        UserEntity carrier = persistUser("uid-extcounts-carrier", "extcountscarrier");
        jdbc.update("UPDATE announcements SET carrier_id = ? WHERE id = ?", carrier.getId(), trip.getId());
        parcel(trip, "DON-CNT00030", "2.00", ExternalParcelStatus.WITH_TRAVELER);

        mockMvc.perform(get("/announcements/{id}", trip.getId()).with(as("uid-extcounts-carrier")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.externalParcelCount").value(1))
                .andExpect(jsonPath("$.externalParcelKg").value(2.0));
    }

    /** Un invité (session anonyme) n'a pas d'équipe, même sous l'identifiant du créateur. */
    @Test
    void detail_ofGuest_hasNullExternalFields() throws Exception {
        parcel(trip, "DON-CNT00040", "2.50", ExternalParcelStatus.WITH_TRAVELER);

        mockMvc.perform(get("/announcements/{id}", trip.getId()).with(authentication(
                        new UsernamePasswordAuthenticationToken(OWNER_UID, null,
                                List.of(new SimpleGrantedAuthority("ROLE_GUEST"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.externalParcelCount").doesNotExist())
                .andExpect(jsonPath("$.externalParcelKg").doesNotExist());
    }

    /** Drapeau éteint : la fiche du trajet reste servie (jamais de 404), sans les deux champs. */
    @Nested
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(properties = "yadony.external-parcels.enabled=false")
    @ActiveProfiles("test")
    @AutoConfigureMockMvc
    class FlagOff {

        @Autowired MockMvc mockMvc;
        @Autowired UserRepository userRepository;
        @Autowired AnnouncementRepository announcementRepository;
        @Autowired ExternalParcelRepository parcels;
        @Autowired JdbcTemplate jdbc;

        @BeforeEach
        void setUp() {
            CompanyTestData.wipe(jdbc);
        }

        @AfterEach
        void wipe() {
            CompanyTestData.wipe(jdbc);
        }

        @Test
        void detail_flagOff_hasNullExternalFields() throws Exception {
            UserEntity ownerOff = persistUser(userRepository, OWNER_UID, "extcountsowneroff");
            AnnouncementEntity tripOff = persistTrip(announcementRepository, ownerOff);
            parcels.saveAndFlush(newParcel(tripOff, "DON-CNT00020", "2.50", ExternalParcelStatus.WITH_TRAVELER));

            mockMvc.perform(get("/announcements/{id}", tripOff.getId()).with(as(OWNER_UID)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(tripOff.getId().toString()))
                    .andExpect(jsonPath("$.externalParcelCount").doesNotExist())
                    .andExpect(jsonPath("$.externalParcelKg").doesNotExist());
        }
    }

    private void parcel(AnnouncementEntity forTrip, String trackingNumber, String kg, ExternalParcelStatus status) {
        parcels.saveAndFlush(newParcel(forTrip, trackingNumber, kg, status));
    }

    private static ExternalParcelEntity newParcel(AnnouncementEntity forTrip, String trackingNumber, String kg,
                                                  ExternalParcelStatus status) {
        UUID token = UUID.randomUUID();
        ExternalParcelEntity p = new ExternalParcelEntity(forTrip.getId(), forTrip.getTravelerId(), forTrip.getTravelerId(),
                trackingNumber,
                token.toString(), token.toString().replace("-", "") + token.toString().replace("-", ""),
                "external-parcels/x.jpg", new BigDecimal(kg), "CLOTHING");
        p.setStatus(status);
        return p;
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private UserEntity persistUser(String uid, String username) {
        return persistUser(userRepository, uid, username);
    }

    private static UserEntity persistUser(UserRepository users, String uid, String username) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setUsername(username);
        u.setFirstName(username);
        u.setLastName("Test");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        return users.saveAndFlush(u);
    }

    private AnnouncementEntity persistTrip(UserEntity creator) {
        return persistTrip(announcementRepository, creator);
    }

    private static AnnouncementEntity persistTrip(AnnouncementRepository repository, UserEntity creator) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(creator.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureCountryCode("FR");
        a.setArrivalCountryCode("SN");
        a.setDepartureDate(LocalDate.now().plusDays(7));
        a.setTransportMode(TransportMode.PLANE);
        a.setCapacityUnit(CapacityUnit.KG_EXACT);
        a.setPickupAddressLabel("Paris CDG");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Dakar Centre");
        a.setDeliveryLat(new BigDecimal("14.693000"));
        a.setDeliveryLng(new BigDecimal("-17.447000"));
        a.setAvailableKg(new BigDecimal("10.00"));
        a.setTotalKg(new BigDecimal("10.00"));
        a.setPricePerKg(new BigDecimal("5.00"));
        a.setStatus(AnnouncementStatus.ACTIVE);
        return repository.saveAndFlush(a);
    }
}
