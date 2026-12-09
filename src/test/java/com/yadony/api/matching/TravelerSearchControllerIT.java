package com.yadony.api.matching;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserBlockEntity;
import com.yadony.api.auth.UserBlockJpaRepository;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /travelers/search} de bout en bout (sécurité, service, SQL sur H2) : qui peut appeler, saisie trop
 * courte, blocage dans les deux sens, et rien de personnel dans le JSON.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DisplayName("GET /travelers/search")
class TravelerSearchControllerIT {

    private static final Set<String> RESULT_KEYS = Set.of("travelerId", "displayName", "username", "avatarUrl",
            "rating", "ratingCount", "openTripCount", "gpPro", "kycVerified", "nextRoute", "openTrips");
    private static final Set<String> ROUTE_KEYS = Set.of("departureCity", "arrivalCity", "departureDate");
    private static final Set<String> TRIP_KEYS = Set.of("id", "departureCity", "arrivalCity", "departureDate");

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired UserBlockJpaRepository userBlockRepository;
    @Autowired TravelerSearchReadModel readModel;

    private UserEntity viewer;
    private UserEntity koro;
    private LocalDate today;
    private AnnouncementEntity koroFirstTrip;

    @BeforeEach
    void seed() {
        userBlockRepository.deleteAll();
        announcementRepository.deleteAll();
        userRepository.deleteAll();
        today = LocalDate.now(ZoneOffset.UTC);
        viewer = user("ts-viewer", "Koralie", "Viewer", "koralie_viewer");
        trip(viewer, today.plusDays(3));
        koro = user("ts-koro", "Koro", "Diallo", "koro_d");
        koro.setAverageRating(new BigDecimal("4.80"));
        koro.setRatingCount(12);
        koro = userRepository.save(koro);
        trip(koro, today.plusDays(9));
        koroFirstTrip = trip(koro, today.plusDays(4));
    }

    @Test
    @DisplayName("sans jeton : 401 en problem+json")
    void withoutAuth_returns401() throws Exception {
        mockMvc.perform(get("/travelers/search").param("q", "koro"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
    }

    @Test
    @DisplayName("un invité (session anonyme) cherche comme un compte")
    void guest_canSearch() throws Exception {
        JsonNode body = search("ts-guest", "ROLE_GUEST", "koro");

        assertThat(body.get("results")).hasSize(1);
        JsonNode r = body.get("results").get(0);
        assertThat(r.get("travelerId").asText()).isEqualTo(koro.getId().toString());
        assertThat(r.get("displayName").asText()).isEqualTo("Koro D.");
        assertThat(r.get("username").asText()).isEqualTo("koro_d");
        assertThat(r.get("openTripCount").asInt()).isEqualTo(2);
        assertThat(r.get("ratingCount").asInt()).isEqualTo(12);
        assertThat(r.get("rating").decimalValue()).isEqualByComparingTo("4.80");
        assertThat(r.get("kycVerified").asBoolean()).isTrue();
        assertThat(r.get("gpPro").asBoolean()).isFalse();
        assertThat(r.get("nextRoute").get("departureCity").asText()).isEqualTo("Paris");
        assertThat(r.get("nextRoute").get("arrivalCity").asText()).isEqualTo("Dakar");
        assertThat(r.get("nextRoute").get("departureDate").asText()).isEqualTo(today.plusDays(4).toString());
        assertThat(r.get("openTrips")).hasSize(2);
        assertThat(r.get("openTrips").get(0).get("id").asText()).isEqualTo(koroFirstTrip.getId().toString());
        assertThat(r.get("openTrips").get(1).get("departureDate").asText()).isEqualTo(today.plusDays(9).toString());
    }

    @Test
    @DisplayName("seuls les voyageurs avec un trajet en ligne : brouillon, caché, passé ou GP Pro sans trajet absents")
    void onlyTravelersWithOpenTrip() throws Exception {
        UserEntity draft = user("ts-draft", "Korka", "Brouillon", "korka_b");
        AnnouncementEntity draftTrip = trip(draft, today.plusDays(5));
        draftTrip.setStatus(AnnouncementStatus.DRAFT);
        announcementRepository.save(draftTrip);
        UserEntity hidden = user("ts-hidden", "Korka", "Cache", "korka_c");
        AnnouncementEntity hiddenTrip = trip(hidden, today.plusDays(5));
        hiddenTrip.setHidden(true);
        announcementRepository.save(hiddenTrip);
        UserEntity past = user("ts-past", "Korka", "Passe", "korka_p");
        trip(past, today.minusDays(1));
        UserEntity gpPro = user("ts-gppro", "Korka", "Pro", "korka_pro");
        gpPro.setGpPro(true);
        userRepository.save(gpPro);
        user("ts-none2", "Korka", "Rien", "korka_r");

        assertThat(search(viewer.getFirebaseUid(), "ROLE_SENDER", "korka").get("results")).isEmpty();
    }

    @Test
    @DisplayName("le SQL de classement compte exactement les trajets que retient la Specification de la recherche")
    void sqlMatchesSpecification() {
        UserEntity mixed = user("ts-mixed", "Koumba", "Mix", "koumba_m");
        trip(mixed, today);
        trip(mixed, today.plusDays(2));
        AnnouncementEntity closed = trip(mixed, today.plusDays(3));
        closed.setHandoverDeadline(java.time.LocalDateTime.now(ZoneOffset.UTC).minusHours(1));
        announcementRepository.save(closed);
        AnnouncementEntity full = trip(mixed, today.plusDays(4));
        full.setStatus(AnnouncementStatus.FULL);
        announcementRepository.save(full);
        AnnouncementEntity linked = trip(mixed, today.plusDays(5));
        linked.setLinkedPackageRequestId(java.util.UUID.randomUUID());
        announcementRepository.save(linked);
        trip(mixed, today.minusDays(2));

        java.time.LocalDateTime now = java.time.LocalDateTime.now(ZoneOffset.UTC);
        for (UserEntity u : List.of(mixed, koro, viewer)) {
            long specCount = announcementRepository.count(AnnouncementSpecification.openInSearch(today, now)
                    .and(AnnouncementSpecification.travelerIdIn(List.of(u.getId()))));
            List<TravelerSearchReadModel.Candidate> sql = readModel.findTravelers(
                    com.yadony.api.common.PersonNameSearch.normalize(u.getUsername()), null, Set.of(), today, now, 8);
            assertThat(sql).extracting(TravelerSearchReadModel.Candidate::openTripCount)
                    .as("trajets ouverts de %s", u.getUsername()).containsExactly((int) specCount);
        }
    }

    @Test
    @DisplayName("un compte sans rôle (tunnel d'inscription) n'y a pas accès : 403")
    void accountWithoutRole_isForbidden() throws Exception {
        mockMvc.perform(get("/travelers/search").param("q", "koro")
                        .with(authentication(new UsernamePasswordAuthenticationToken("ts-none", null, List.of()))))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("saisie de moins de 2 caractères (ou vide, ou absente) : 200 et liste vide")
    void shortQuery_returnsEmptyList() throws Exception {
        assertThat(search(viewer.getFirebaseUid(), "ROLE_SENDER", "k").get("results")).isEmpty();
        assertThat(search(viewer.getFirebaseUid(), "ROLE_SENDER", " @k ").get("results")).isEmpty();
        assertThat(search(viewer.getFirebaseUid(), "ROLE_SENDER", "").get("results")).isEmpty();
        mockMvc.perform(get("/travelers/search").with(asUser(viewer.getFirebaseUid(), "ROLE_SENDER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results").isEmpty());
    }

    @Test
    @DisplayName("l'identifiant avec @, sans accent ni casse ; l'appelant ne se trouve jamais lui-même")
    void usernameWithAt_andViewerNeverListed() throws Exception {
        assertThat(ids(search(viewer.getFirebaseUid(), "ROLE_SENDER", "@KORO_"))).containsExactly(koro.getId().toString());
        // « Kor » vise Koro et Koralie (l'appelant) : seul Koro revient.
        assertThat(ids(search(viewer.getFirebaseUid(), "ROLE_SENDER", "kör"))).containsExactly(koro.getId().toString());
    }

    @Test
    @DisplayName("un voyageur que l'appelant a bloqué n'apparaît pas")
    void blockedByViewer_isHidden() throws Exception {
        block(viewer, koro);
        assertThat(search(viewer.getFirebaseUid(), "ROLE_SENDER", "koro").get("results")).isEmpty();
    }

    @Test
    @DisplayName("un voyageur qui a bloqué l'appelant n'apparaît pas")
    void viewerBlockedByTraveler_isHidden() throws Exception {
        block(koro, viewer);
        assertThat(search(viewer.getFirebaseUid(), "ROLE_SENDER", "koro").get("results")).isEmpty();
    }

    @Test
    @DisplayName("le JSON ne contient que les champs du contrat : ni nom complet, ni uid, ni rien de personnel")
    void json_exposesOnlyContractFields() throws Exception {
        String raw = mockMvc.perform(get("/travelers/search").param("q", "koro")
                        .with(asUser(viewer.getFirebaseUid(), "ROLE_SENDER")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode body = objectMapper.readTree(raw);

        assertThat(fieldNames(body)).containsExactly("results");
        JsonNode r = body.get("results").get(0);
        assertThat(fieldNames(r)).containsExactlyInAnyOrderElementsOf(RESULT_KEYS);
        assertThat(fieldNames(r.get("nextRoute"))).containsExactlyInAnyOrderElementsOf(ROUTE_KEYS);
        assertThat(fieldNames(r.get("openTrips").get(0))).containsExactlyInAnyOrderElementsOf(TRIP_KEYS);
        assertThat(raw).doesNotContain("Diallo").doesNotContain("ts-koro")
                .doesNotContainIgnoringCase("phone").doesNotContainIgnoringCase("email");
    }

    private JsonNode search(String uid, String role, String q) throws Exception {
        String raw = mockMvc.perform(get("/travelers/search").param("q", q).with(asUser(uid, role)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results").isArray())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(raw);
    }

    private static org.springframework.test.web.servlet.request.RequestPostProcessor asUser(String uid, String role) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority(role))));
    }

    private static List<String> ids(JsonNode body) {
        List<String> ids = new ArrayList<>();
        body.get("results").forEach(r -> ids.add(r.get("travelerId").asText()));
        return ids;
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        for (Iterator<String> it = node.fieldNames(); it.hasNext(); ) {
            names.add(it.next());
        }
        return names;
    }

    private void block(UserEntity blocker, UserEntity blocked) {
        UserBlockEntity block = new UserBlockEntity();
        block.setBlockerId(blocker.getId());
        block.setBlockedId(blocked.getId());
        userBlockRepository.save(block);
    }

    private UserEntity user(String uid, String firstName, String lastName, String username) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setFirstName(firstName);
        u.setLastName(lastName);
        u.setUsername(username);
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.VERIFIED);
        u.setRoles(new HashSet<>(List.of(Role.TRAVELER, Role.SENDER)));
        return userRepository.save(u);
    }

    private AnnouncementEntity trip(UserEntity owner, LocalDate date) {
        AnnouncementEntity e = new AnnouncementEntity();
        e.setTravelerId(owner.getId());
        e.setDepartureCity("Paris");
        e.setArrivalCity("Dakar");
        e.setDepartureDate(date);
        e.setAvailableKg(new BigDecimal("8"));
        e.setTotalKg(new BigDecimal("8"));
        e.setPricePerKg(new BigDecimal("12"));
        e.setPricePerKgEur(new BigDecimal("12"));
        e.setCurrency("EUR");
        e.setStatus(AnnouncementStatus.ACTIVE);
        e.setTransportMode(TransportMode.PLANE);
        e.setPickupAddressLabel("Test pickup");
        e.setPickupLat(BigDecimal.valueOf(48.8566));
        e.setPickupLng(BigDecimal.valueOf(2.3522));
        e.setDeliveryAddressLabel("Test delivery");
        e.setDeliveryLat(BigDecimal.valueOf(14.6928));
        e.setDeliveryLng(BigDecimal.valueOf(-17.4467));
        return announcementRepository.save(e);
    }
}
