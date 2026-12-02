package com.yadony.api.matching;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.company.StoreEntity;
import com.yadony.api.company.StoreRepository;
import com.yadony.api.payments.cash.PaymentMethod;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Drapeau {@code yadony.company.stores.enabled} éteint : les identifiants de magasin envoyés sont ignorés sans
 * erreur, l'adresse libre fait foi, aucun champ magasin dans les réponses (trajet, fiche colis, profil public).
 */
@SpringBootTest(properties = "yadony.company.stores.enabled=false")
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AnnouncementStoresFlagOffIntegrationTest {

    private static final String COMPANY_UID = "uid-tripstores-off-co";
    private static final String SENDER_UID = "uid-tripstores-off-sender";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired StoreRepository storeRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired JdbcTemplate jdbc;
    @org.springframework.boot.test.mock.mockito.SpyBean UserRepository spyUsers;

    private UserEntity company;
    private UserEntity sender;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.doAnswer(inv -> spyUsers.findById(inv.getArgument(0)))
                .when(spyUsers).findByIdForUpdate(org.mockito.ArgumentMatchers.any());
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
        UserEntity co = base(COMPANY_UID, "tsoffco");
        co.setGpPro(true);
        co.setBusinessName("Ets Kone");
        co.setBusinessCountry("FR");
        company = userRepository.save(co);
        sender = userRepository.save(base(SENDER_UID, "tsoffsender"));
    }

    @AfterEach
    void wipe() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
    }

    private static UserEntity base(String uid, String username) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setUsername(username);
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(new HashSet<>(Set.of(Role.SENDER, Role.TRAVELER)));
        u.setKycStatus(KycStatus.VERIFIED);
        return u;
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    @Test
    void flag_off_hides_store_fields_and_rejects_store_ids_silently() throws Exception {
        StoreEntity store = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Paris 18e",
                "12 rue Marcadet", "Paris", "FR", new BigDecimal("48.891200"), new BigDecimal("2.345600"),
                "+33142000000", "Europe/Paris", "{}"));
        String date = LocalDate.now().plusDays(10).toString();
        String body = """
            {
              "departureCity": "Paris", "arrivalCity": "Abidjan", "departureDate": "%s", "departureTime": "10:00",
              "availableKg": 10, "pricePerKg": 5, "transportMode": "PLANE", "currency": "EUR",
              "acceptedPaymentMethods": ["CASH"],
              "pickupAddress": {"label": "Gare de Lyon", "lat": 48.844, "lng": 2.374},
              "deliveryAddress": {"label": "Cocody", "lat": 5.35, "lng": -3.99},
              "handoverDeadline": "%sT07:30:00",
              "departureStoreId": "%s", "arrivalStoreId": "%s"
            }
            """.formatted(date, date, store.getId(), store.getId());

        String created = mockMvc.perform(post("/announcements").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID tripId = UUID.fromString(new ObjectMapper().readTree(created).get("id").asText());

        AnnouncementEntity trip = announcementRepository.findById(tripId).orElseThrow();
        assertThat(trip.getDepartureStoreId()).isNull();
        assertThat(trip.getArrivalStoreId()).isNull();
        assertThat(trip.getPickupAddressLabel()).isEqualTo("Gare de Lyon");
        assertThat(trip.getDeliveryAddressLabel()).isEqualTo("Cocody");

        // Même un trajet qui porte déjà un magasin (posé en base) ne le montre pas, drapeau éteint.
        jdbc.update("UPDATE announcements SET departure_store_id = ? WHERE id = ?", store.getId(), tripId);
        mockMvc.perform(get("/announcements/" + tripId).with(as(SENDER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.departureStore").doesNotExist())
                .andExpect(jsonPath("$.arrivalStore").doesNotExist());

        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(tripId);
        bid.setSenderId(sender.getId());
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setCurrency("EUR");
        bid.setPaymentMethod(PaymentMethod.CASH);
        bid.setStatus(BidStatus.ACCEPTED);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        bid = bidRepository.saveAndFlush(bid);
        mockMvc.perform(get("/bids/" + bid.getId()).with(as(SENDER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.departureStore").doesNotExist());

        mockMvc.perform(get("/users/" + company.getId() + "/profile-public").with(as(SENDER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stores.length()").value(0));
    }
}
