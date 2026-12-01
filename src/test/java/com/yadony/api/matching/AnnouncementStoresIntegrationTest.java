package com.yadony.api.matching;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.matching.reception.BidRecipientLinkEntity;
import com.yadony.api.matching.reception.ReceptionLinkStatus;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.tracking.TrackingEventEntity;
import com.yadony.api.tracking.TrackingEventRepository;
import com.yadony.api.tracking.TrackingEventType;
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
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Magasins de départ et d'arrivée d'un trajet de société, de bout en bout (drapeau allumé dans le profil de test) :
 * création et modification d'annonce, fiche du trajet, fiche colis de l'expéditeur, archivage refusé sur la vraie
 * requête SQL.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AnnouncementStoresIntegrationTest {

    private static final String COMPANY_UID = "uid-tripstores-co";
    private static final String OTHER_UID = "uid-tripstores-other";
    private static final String PLAIN_UID = "uid-tripstores-plain";
    private static final String SENDER_UID = "uid-tripstores-sender";
    private static final String PHONE = "+33142000000";

    private static final String ALWAYS_OPEN = """
            {"monday":[{"open":"00:00","close":"24:00"}],"tuesday":[{"open":"00:00","close":"24:00"}],
             "wednesday":[{"open":"00:00","close":"24:00"}],"thursday":[{"open":"00:00","close":"24:00"}],
             "friday":[{"open":"00:00","close":"24:00"}],"saturday":[{"open":"00:00","close":"24:00"}],
             "sunday":[{"open":"00:00","close":"24:00"}]}""";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired TrackingEventRepository trackingEventRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.yadony.api.matching.reception.BidRecipientLinkRepository receptionLinkRepository;
    /** H2 ne connaît pas « FOR NO KEY UPDATE » (verrous du plafond hebdomadaire) : lecture simple à la place. */
    @org.springframework.boot.test.mock.mockito.SpyBean UserRepository spyUsers;

    private final ObjectMapper mapper = new ObjectMapper();
    private UserEntity company;
    private UserEntity sender;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.doAnswer(inv -> spyUsers.findById(inv.getArgument(0)))
                .when(spyUsers).findByIdForUpdate(org.mockito.ArgumentMatchers.any());
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
        company = userRepository.save(company(COMPANY_UID, "tscompany"));
        userRepository.save(company(OTHER_UID, "tsother"));
        userRepository.save(base(PLAIN_UID, "tsplain"));
        sender = userRepository.save(base(SENDER_UID, "tssender"));
    }

    @AfterEach
    void wipe() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
    }

    private static UserEntity base(String uid, String username) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setUsername(username);
        u.setFirstName("Awa");
        u.setLastName("Kone");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(new HashSet<>(Set.of(Role.SENDER, Role.TRAVELER)));
        u.setKycStatus(KycStatus.VERIFIED);
        return u;
    }

    private static UserEntity company(String uid, String username) {
        UserEntity u = base(uid, username);
        u.setGpPro(true);
        u.setBusinessName("Ets Kone");
        u.setBusinessCountry("FR");
        return u;
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private String storeBody(String name, String label, String lat, String lng) {
        return """
                {"name":"%s","addressLabel":"%s","city":"Ville","country":"FR","lat":%s,"lng":%s,
                 "phoneE164":"%s","timezone":"Europe/Paris","openingHours":%s}""".formatted(name, label, lat, lng,
                PHONE, ALWAYS_OPEN);
    }

    private UUID createStore(String uid, String name, String label, String lat, String lng) throws Exception {
        String json = mockMvc.perform(post("/company/stores").with(as(uid))
                        .contentType(MediaType.APPLICATION_JSON).content(storeBody(name, label, lat, lng)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(mapper.readTree(json).get("id").asText());
    }

    /** PUT d'une ancienne app : aucun champ magasin. */
    private static String tripBodyWithoutStoreFields() {
        return tripBody(null, null).replace(",\n  \"departureStoreId\": null,\n  \"arrivalStoreId\": null", "");
    }

    private static String tripBodyRemoving(String flag) {
        return tripBody(null, null).replace("\"arrivalStoreId\": null", "\"arrivalStoreId\": null,\n  \"" + flag + "\": true");
    }

    private static String tripBody(UUID departureStoreId, UUID arrivalStoreId) {
        String date = LocalDate.now().plusDays(10).toString();
        return """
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
              "pickupAddress": {"label": "Gare de Lyon", "lat": 48.844, "lng": 2.374},
              "deliveryAddress": {"label": "Cocody", "lat": 5.35, "lng": -3.99},
              "handoverDeadline": "%sT07:30:00",
              "departureStoreId": %s,
              "arrivalStoreId": %s
            }
            """.formatted(date, date, quoted(departureStoreId), quoted(arrivalStoreId));
    }

    private static String quoted(UUID id) {
        return id == null ? "null" : "\"" + id + "\"";
    }

    private UUID createTrip(String uid, UUID departureStoreId, UUID arrivalStoreId) throws Exception {
        String json = mockMvc.perform(post("/announcements").with(as(uid))
                        .contentType(MediaType.APPLICATION_JSON).content(tripBody(departureStoreId, arrivalStoreId)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(mapper.readTree(json).get("id").asText());
    }

    private BidEntity bid(UUID tripId, BidStatus status) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(tripId);
        bid.setSenderId(sender.getId());
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setCurrency("EUR");
        bid.setPaymentMethod(PaymentMethod.CASH);
        bid.setStatus(status);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        return bidRepository.saveAndFlush(bid);
    }

    private long storesAudits(UUID tripId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = 'TRIP_STORES_CHANGED' "
                + "AND entity_id = ?", Long.class, tripId);
        return n == null ? 0 : n;
    }

    @Test
    void departure_store_copies_address_and_coords() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet, 75018 Paris", "48.8912", "2.3456");

        UUID tripId = createTrip(COMPANY_UID, paris, null);

        AnnouncementEntity trip = announcementRepository.findById(tripId).orElseThrow();
        assertThat(trip.getDepartureStoreId()).isEqualTo(paris);
        assertThat(trip.getPickupAddressLabel()).isEqualTo("12 rue Marcadet, 75018 Paris");
        assertThat(trip.getPickupLat()).isEqualByComparingTo("48.891200");
        assertThat(trip.getPickupLng()).isEqualByComparingTo("2.345600");
        assertThat(storesAudits(tripId)).isEqualTo(1);
    }

    @Test
    void arrival_only_keeps_free_pickup_address() throws Exception {
        UUID abidjan = createStore(COMPANY_UID, "Abidjan Plateau", "Avenue Chardy, Plateau", "5.32", "-4.02");

        UUID tripId = createTrip(COMPANY_UID, null, abidjan);

        AnnouncementEntity trip = announcementRepository.findById(tripId).orElseThrow();
        assertThat(trip.getDepartureStoreId()).isNull();
        assertThat(trip.getPickupAddressLabel()).isEqualTo("Gare de Lyon");
        assertThat(trip.getArrivalStoreId()).isEqualTo(abidjan);
        assertThat(trip.getDeliveryAddressLabel()).isEqualTo("Avenue Chardy, Plateau");
        assertThat(trip.getDeliveryLat()).isEqualByComparingTo("5.320000");
    }

    @Test
    void non_company_trip_with_store_is_403() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        mockMvc.perform(post("/announcements").with(as(PLAIN_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(tripBody(paris, null)))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("stores-company-only"));
        assertThat(announcementRepository.count()).isZero();
    }

    @Test
    void store_of_other_company_is_404() throws Exception {
        UUID foreign = createStore(OTHER_UID, "Autre", "1 rue Ailleurs", "48.85", "2.35");
        mockMvc.perform(post("/announcements").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(tripBody(null, foreign)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("store-not-found"));
        assertThat(announcementRepository.count()).isZero();
    }

    @Test
    void archived_store_is_404() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        mockMvc.perform(post("/company/stores/" + paris + "/archive").with(as(COMPANY_UID)))
                .andExpect(status().isNoContent());
        mockMvc.perform(post("/announcements").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(tripBody(paris, null)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("store-not-found"));
    }

    @Test
    void later_store_address_change_does_not_change_trip_address() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet, 75018 Paris", "48.8912", "2.3456");
        UUID tripId = createTrip(COMPANY_UID, paris, null);

        mockMvc.perform(put("/company/stores/" + paris).with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(storeBody("Paris Barbès", "1 boulevard Barbès", "48.88", "2.35")))
                .andExpect(status().isOk());

        mockMvc.perform(get("/announcements/" + tripId).with(as(PLAIN_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pickupAddress.label").value("12 rue Marcadet, 75018 Paris"))
                // nom et horaires du magasin lus en direct
                .andExpect(jsonPath("$.departureStore.name").value("Paris Barbès"));
        // Modifier le trajet sans changer de magasin garde l'adresse copiée, même si le client renvoie autre chose.
        mockMvc.perform(put("/announcements/" + tripId).with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(tripBody(paris, null)))
                .andExpect(status().isOk());
        assertThat(announcementRepository.findById(tripId).orElseThrow().getPickupAddressLabel())
                .isEqualTo("12 rue Marcadet, 75018 Paris");
        assertThat(storesAudits(tripId)).isEqualTo(1);
    }

    @Test
    void detail_shows_store_hours_and_openNow_without_phone() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        UUID abidjan = createStore(COMPANY_UID, "Abidjan Plateau", "Avenue Chardy", "5.32", "-4.02");
        UUID tripId = createTrip(COMPANY_UID, paris, abidjan);

        String body = mockMvc.perform(get("/announcements/" + tripId).with(as(PLAIN_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.departureStore.id").value(paris.toString()))
                .andExpect(jsonPath("$.departureStore.name").value("Paris 18e"))
                .andExpect(jsonPath("$.departureStore.openNow").value(true))
                .andExpect(jsonPath("$.departureStore.openingHours.monday[0].open").value("00:00"))
                .andExpect(jsonPath("$.arrivalStore.name").value("Abidjan Plateau"))
                .andExpect(jsonPath("$.departureStore.phoneE164").doesNotExist())
                .andExpect(jsonPath("$.arrivalStore.phoneE164").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain(PHONE);
    }

    @Test
    void guest_detail_has_no_store_like_no_exact_address() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        UUID tripId = createTrip(COMPANY_UID, paris, null);
        mockMvc.perform(get("/announcements/" + tripId).with(authentication(new UsernamePasswordAuthenticationToken(
                        "uid-tripstores-guest", null, List.of(new SimpleGrantedAuthority("ROLE_GUEST"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pickupAddress").doesNotExist())
                .andExpect(jsonPath("$.departureStore").doesNotExist());
    }

    @Test
    void sender_parcel_sheet_shows_store_phone() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        UUID abidjan = createStore(COMPANY_UID, "Abidjan Plateau", "Avenue Chardy", "5.32", "-4.02");
        UUID tripId = createTrip(COMPANY_UID, paris, abidjan);
        BidEntity parcel = bid(tripId, BidStatus.ACCEPTED);

        mockMvc.perform(get("/bids/" + parcel.getId()).with(as(SENDER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.departureStore.name").value("Paris 18e"))
                .andExpect(jsonPath("$.departureStore.phoneE164").value(PHONE))
                .andExpect(jsonPath("$.departureStore.openNow").value(true))
                .andExpect(jsonPath("$.arrivalStore.phoneE164").value(PHONE))
                .andExpect(jsonPath("$.handoverAddress.label").value("12 rue Marcadet"));

        // La société (créatrice du trajet) lit la même fiche, sans le téléphone.
        String asCompany = mockMvc.perform(get("/bids/" + parcel.getId()).with(as(COMPANY_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.departureStore.name").value("Paris 18e"))
                .andExpect(jsonPath("$.departureStore.phoneE164").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(asCompany).doesNotContain(PHONE);
    }

    @Test
    void sender_parcel_sheet_of_a_dead_parcel_has_no_departure_store_phone() throws Exception {
        // Revue finale, point 10 : le téléphone du magasin de départ n'est servi qu'aux colis encore dans la course.
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        UUID tripId = createTrip(COMPANY_UID, paris, null);
        for (BidStatus dead : new BidStatus[] {BidStatus.CANCELLED, BidStatus.REJECTED, BidStatus.EXPIRED,
                BidStatus.NO_SHOW, BidStatus.PARCEL_REFUSED, BidStatus.PENDING, BidStatus.COMPLETED}) {
            BidEntity parcel = bid(tripId, dead);
            String body = mockMvc.perform(get("/bids/" + parcel.getId()).with(as(SENDER_UID)))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).as(dead.name()).doesNotContain(PHONE);
        }
        for (BidStatus live : new BidStatus[] {BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT,
                BidStatus.ARRIVED}) {
            BidEntity parcel = bid(tripId, live);
            mockMvc.perform(get("/bids/" + parcel.getId()).with(as(SENDER_UID)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.departureStore.phoneE164").value(PHONE));
        }
    }

    @Test
    void carrier_and_linked_recipient_never_get_store_phone() throws Exception {
        // Revue finale, point 11 : ni le porteur ni le destinataire rattaché ne lisent le téléphone du magasin.
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        UUID abidjan = createStore(COMPANY_UID, "Abidjan Plateau", "Avenue Chardy", "5.32", "-4.02");
        UUID tripId = createTrip(COMPANY_UID, paris, abidjan);
        BidEntity parcel = bid(tripId, BidStatus.IN_TRANSIT);
        UserEntity carrier = userRepository.save(base("uid-tripstores-carrier", "tscarrier"));
        jdbc.update("UPDATE announcements SET carrier_id = ? WHERE id = ?", carrier.getId(), tripId);
        UserEntity recipient = userRepository.save(base("uid-tripstores-recipient", "tsrecipient"));
        BidRecipientLinkEntity link = new BidRecipientLinkEntity(parcel.getId(), recipient.getId());
        link.respond(ReceptionLinkStatus.CONFIRMED, OffsetDateTime.now(ZoneOffset.UTC));
        receptionLinkRepository.saveAndFlush(link);

        for (String uid : List.of("uid-tripstores-carrier", "uid-tripstores-recipient")) {
            var bidSheet = mockMvc.perform(get("/bids/" + parcel.getId()).with(as(uid))).andReturn().getResponse();
            assertThat(bidSheet.getContentAsString()).as(uid).doesNotContain(PHONE);
        }
        String reception = mockMvc.perform(get("/receptions/" + parcel.getId()).with(as("uid-tripstores-recipient")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(reception).doesNotContain(PHONE);
        String assigned = mockMvc.perform(get("/me/carrier-assignments/" + tripId).with(as("uid-tripstores-carrier")))
                .andReturn().getResponse().getContentAsString();
        assertThat(assigned).doesNotContain(PHONE);
    }

    @Test
    void other_user_parcel_sheet_404_or_no_phone() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        UUID tripId = createTrip(COMPANY_UID, paris, null);
        BidEntity parcel = bid(tripId, BidStatus.ACCEPTED);

        var response = mockMvc.perform(get("/bids/" + parcel.getId()).with(as(PLAIN_UID)))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isBetween(400, 499);
        assertThat(response.getContentAsString()).doesNotContain(PHONE);
    }

    @Test
    void change_departure_store_after_depart_is_409() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        UUID lyon = createStore(COMPANY_UID, "Lyon", "1 place Bellecour", "45.7578", "4.8320");
        UUID tripId = createTrip(COMPANY_UID, paris, null);
        BidEntity parcel = bid(tripId, BidStatus.HANDED_OVER);
        TrackingEventEntity depart = new TrackingEventEntity();
        depart.setBidId(parcel.getId());
        depart.setEventType(TrackingEventType.DEPART);
        depart.setScannedAt(LocalDateTime.now().minusHours(1));
        trackingEventRepository.saveAndFlush(depart);

        mockMvc.perform(put("/announcements/" + tripId).with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(tripBody(lyon, null)))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("departure-store-locked"));
        assertThat(announcementRepository.findById(tripId).orElseThrow().getDepartureStoreId()).isEqualTo(paris);
    }

    @Test
    void change_arrival_store_after_delivery_is_409() throws Exception {
        UUID abidjan = createStore(COMPANY_UID, "Abidjan Plateau", "Avenue Chardy", "5.32", "-4.02");
        UUID tripId = createTrip(COMPANY_UID, null, abidjan);
        bid(tripId, BidStatus.COMPLETED);

        mockMvc.perform(put("/announcements/" + tripId).with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(tripBodyRemoving("removeArrivalStore")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("arrival-store-locked"));
    }

    @Test
    void update_selects_a_new_departure_store_and_is_audited() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        UUID lyon = createStore(COMPANY_UID, "Lyon", "1 place Bellecour", "45.7578", "4.8320");
        UUID tripId = createTrip(COMPANY_UID, paris, null);

        mockMvc.perform(put("/announcements/" + tripId).with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(tripBody(lyon, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.departureStore.name").value("Lyon"))
                .andExpect(jsonPath("$.pickupAddress.label").value("1 place Bellecour"));
        assertThat(storesAudits(tripId)).isEqualTo(2);

        // Retirer le magasin (explicitement) : l'adresse libre envoyée reprend sa place.
        mockMvc.perform(put("/announcements/" + tripId).with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(tripBodyRemoving("removeDepartureStore")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.departureStore").doesNotExist())
                .andExpect(jsonPath("$.pickupAddress.label").value("Gare de Lyon"));
    }

    @Test
    void update_without_store_fields_keeps_stores() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        UUID abidjan = createStore(COMPANY_UID, "Abidjan Plateau", "Avenue Chardy", "5.32", "-4.02");
        UUID tripId = createTrip(COMPANY_UID, paris, abidjan);
        String body = tripBodyWithoutStoreFields();
        assertThat(body).doesNotContain("StoreId").doesNotContain("remove");

        mockMvc.perform(put("/announcements/" + tripId).with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.departureStore.id").value(paris.toString()))
                .andExpect(jsonPath("$.arrivalStore.id").value(abidjan.toString()));
        AnnouncementEntity trip = announcementRepository.findById(tripId).orElseThrow();
        assertThat(trip.getDepartureStoreId()).isEqualTo(paris);
        assertThat(trip.getArrivalStoreId()).isEqualTo(abidjan);
        assertThat(trip.getPickupAddressLabel()).isEqualTo("12 rue Marcadet");
        assertThat(storesAudits(tripId)).isEqualTo(1);
    }

    @Test
    void update_without_store_fields_after_depart_is_not_409() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        UUID tripId = createTrip(COMPANY_UID, paris, null);
        BidEntity parcel = bid(tripId, BidStatus.HANDED_OVER);
        TrackingEventEntity depart = new TrackingEventEntity();
        depart.setBidId(parcel.getId());
        depart.setEventType(TrackingEventType.DEPART);
        depart.setScannedAt(LocalDateTime.now().minusHours(1));
        trackingEventRepository.saveAndFlush(depart);

        // Le refus reste celui d'avant les magasins (colis en cours), pas departure-store-locked.
        mockMvc.perform(put("/announcements/" + tripId).with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(tripBodyWithoutStoreFields()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("modification-impossible"));
        assertThat(announcementRepository.findById(tripId).orElseThrow().getDepartureStoreId()).isEqualTo(paris);
    }

    @Test
    void remove_departure_store_explicitly() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        UUID tripId = createTrip(COMPANY_UID, paris, null);

        mockMvc.perform(put("/announcements/" + tripId).with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(tripBodyRemoving("removeDepartureStore")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.departureStore").doesNotExist())
                .andExpect(jsonPath("$.pickupAddress.label").value("Gare de Lyon"));
        assertThat(announcementRepository.findById(tripId).orElseThrow().getDepartureStoreId()).isNull();
        assertThat(storesAudits(tripId)).isEqualTo(2);
    }

    @Test
    void remove_and_id_together_is_422() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        UUID lyon = createStore(COMPANY_UID, "Lyon", "1 place Bellecour", "45.7578", "4.8320");
        UUID tripId = createTrip(COMPANY_UID, paris, null);

        mockMvc.perform(put("/announcements/" + tripId).with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(tripBody(lyon, null).replace("\"arrivalStoreId\": null",
                                "\"arrivalStoreId\": null,\n  \"removeDepartureStore\": true")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("store-selection-conflict"));
        assertThat(announcementRepository.findById(tripId).orElseThrow().getDepartureStoreId()).isEqualTo(paris);
    }

    @Test
    void archive_store_used_by_unfinished_trip_is_409_store_in_use() throws Exception {
        UUID paris = createStore(COMPANY_UID, "Paris 18e", "12 rue Marcadet", "48.8912", "2.3456");
        UUID tripId = createTrip(COMPANY_UID, null, paris);

        // Vraie requête SQL (StoreRepository#isUsedByUnfinishedTrip) sur les colonnes de V410.
        mockMvc.perform(post("/company/stores/" + paris + "/archive").with(as(COMPANY_UID)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("store-in-use"));

        jdbc.update("UPDATE announcements SET status = 'COMPLETED' WHERE id = ?", tripId);
        mockMvc.perform(post("/company/stores/" + paris + "/archive").with(as(COMPANY_UID)))
                .andExpect(status().isNoContent());
    }
}
