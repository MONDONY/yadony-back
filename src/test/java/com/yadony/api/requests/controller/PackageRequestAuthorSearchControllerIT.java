package com.yadony.api.requests.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserBlockEntity;
import com.yadony.api.auth.UserBlockJpaRepository;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.PersonNameSearch;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.requests.entity.PackageRequestEntity;
import com.yadony.api.requests.entity.PackageRequestStatus;
import com.yadony.api.requests.entity.ParcelSize;
import com.yadony.api.requests.repository.PackageRequestAuthorSearchReadModel;
import com.yadony.api.requests.repository.PackageRequestRepository;
import com.yadony.api.requests.specification.PackageRequestSpecifications;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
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
 * {@code GET /package-requests/authors/search} de bout en bout (sécurité, service, SQL sur H2) : qui peut appeler,
 * saisie trop courte, seulement les auteurs d'une demande en ligne, blocage dans les deux sens, rien de personnel
 * dans le JSON.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DisplayName("GET /package-requests/authors/search")
class PackageRequestAuthorSearchControllerIT {

    private static final Set<String> RESULT_KEYS = Set.of("userId", "displayName", "username", "avatarUrl",
            "rating", "ratingCount", "kycVerified", "openRequestCount", "openRequests");
    private static final Set<String> REQUEST_KEYS = Set.of("id", "departureCity", "arrivalCity", "desiredDate");

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired PackageRequestRepository packageRequestRepository;
    @Autowired UserBlockJpaRepository userBlockRepository;
    @Autowired PackageRequestAuthorSearchReadModel readModel;

    private UserEntity viewer;
    private UserEntity ndeye;
    private PackageRequestEntity ndeyeFirst;
    private LocalDate today;

    @BeforeEach
    void seed() {
        userBlockRepository.deleteAll();
        packageRequestRepository.deleteAll();
        announcementRepository.deleteAll();
        userRepository.deleteAll();
        today = LocalDate.now(ZoneOffset.UTC);
        viewer = user("pa-viewer", "Ndella", "Viewer", "ndella_viewer");
        request(viewer, today.plusDays(3), PackageRequestStatus.OPEN);
        ndeye = user("pa-ndeye", "Ndèye", "Fall", "ndeye_f");
        request(ndeye, null, PackageRequestStatus.NEGOTIATING);
        ndeyeFirst = request(ndeye, today.plusDays(6), PackageRequestStatus.OPEN);
    }

    @Test
    @DisplayName("sans jeton : 401 en problem+json")
    void withoutAuth_returns401() throws Exception {
        mockMvc.perform(get("/package-requests/authors/search").param("q", "ndeye"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
    }

    @Test
    @DisplayName("mêmes rôles que la recherche de colis : un expéditeur seul est refusé (403)")
    void senderOnly_isForbidden() throws Exception {
        mockMvc.perform(get("/package-requests/authors/search").param("q", "ndeye")
                        .with(asUser("pa-sender", "ROLE_SENDER")))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("un invité trouve l'auteur, ses demandes par date (sans date en dernier)")
    void guest_canSearch() throws Exception {
        JsonNode body = search("pa-guest", "ROLE_GUEST", "NDEYE");

        assertThat(body.get("results")).hasSize(1);
        JsonNode r = body.get("results").get(0);
        assertThat(r.get("userId").asText()).isEqualTo(ndeye.getId().toString());
        assertThat(r.get("displayName").asText()).isEqualTo("Ndèye F.");
        assertThat(r.get("username").asText()).isEqualTo("ndeye_f");
        assertThat(r.get("kycVerified").asBoolean()).isTrue();
        assertThat(r.get("openRequestCount").asInt()).isEqualTo(2);
        assertThat(r.get("openRequests")).hasSize(2);
        assertThat(r.get("openRequests").get(0).get("id").asText()).isEqualTo(ndeyeFirst.getId().toString());
        assertThat(r.get("openRequests").get(0).get("desiredDate").asText()).isEqualTo(today.plusDays(6).toString());
        assertThat(r.get("openRequests").get(1).get("desiredDate").isNull()).isTrue();
    }

    @Test
    @DisplayName("saisie de moins de 2 caractères (ou absente) : 200 et liste vide")
    void shortQuery_returnsEmptyList() throws Exception {
        assertThat(search(viewer.getFirebaseUid(), "ROLE_TRAVELER", "n").get("results")).isEmpty();
        assertThat(search(viewer.getFirebaseUid(), "ROLE_TRAVELER", " @ ").get("results")).isEmpty();
        mockMvc.perform(get("/package-requests/authors/search").with(asUser(viewer.getFirebaseUid(), "ROLE_TRAVELER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results").isEmpty());
    }

    @Test
    @DisplayName("l'appelant ne se trouve jamais lui-même")
    void viewerNeverListed() throws Exception {
        assertThat(ids(search(viewer.getFirebaseUid(), "ROLE_TRAVELER", "nd"))).containsExactly(ndeye.getId().toString());
    }

    @Test
    @DisplayName("seuls les auteurs d'une demande en ligne : brouillon, fermée ou sans demande absents")
    void onlyAuthorsWithOpenRequest() throws Exception {
        UserEntity draft = user("pa-draft", "Ndoumbe", "Brouillon", "ndoumbe_b");
        request(draft, today.plusDays(4), PackageRequestStatus.DRAFT);
        UserEntity closed = user("pa-closed", "Ndoumbe", "Fermee", "ndoumbe_f");
        request(closed, today.plusDays(4), PackageRequestStatus.ACCEPTED);
        request(closed, today.plusDays(4), PackageRequestStatus.EXPIRED);
        request(closed, today.plusDays(4), PackageRequestStatus.CANCELLED);
        user("pa-none", "Ndoumbe", "Rien", "ndoumbe_r");

        assertThat(search(viewer.getFirebaseUid(), "ROLE_TRAVELER", "ndoumbe").get("results")).isEmpty();
    }

    @Test
    @DisplayName("un auteur que l'appelant a bloqué, ou qui a bloqué l'appelant, n'apparaît pas")
    void blockedBothWays_isHidden() throws Exception {
        block(viewer, ndeye);
        assertThat(search(viewer.getFirebaseUid(), "ROLE_TRAVELER", "ndeye").get("results")).isEmpty();
        userBlockRepository.deleteAll();
        block(ndeye, viewer);
        assertThat(search(viewer.getFirebaseUid(), "ROLE_TRAVELER", "ndeye").get("results")).isEmpty();
    }

    @Test
    @DisplayName("le JSON ne contient que les champs du contrat : ni nom complet, ni uid, ni rien de personnel")
    void json_exposesOnlyContractFields() throws Exception {
        String raw = mockMvc.perform(get("/package-requests/authors/search").param("q", "ndeye")
                        .with(asUser(viewer.getFirebaseUid(), "ROLE_TRAVELER")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode body = objectMapper.readTree(raw);

        assertThat(fieldNames(body)).containsExactly("results");
        JsonNode r = body.get("results").get(0);
        assertThat(fieldNames(r)).containsExactlyInAnyOrderElementsOf(RESULT_KEYS);
        assertThat(fieldNames(r.get("openRequests").get(0))).containsExactlyInAnyOrderElementsOf(REQUEST_KEYS);
        assertThat(raw).doesNotContain("Fall").doesNotContain("pa-ndeye")
                .doesNotContainIgnoringCase("phone").doesNotContainIgnoringCase("email");
    }

    @Test
    @DisplayName("le SQL de classement compte exactement les demandes que retient la Specification de la recherche")
    void sqlMatchesSpecification() {
        UserEntity mixed = user("pa-mixed", "Ngoné", "Mix", "ngone_m");
        for (PackageRequestStatus s : PackageRequestStatus.values()) {
            request(mixed, today.plusDays(2), s);
        }
        PackageRequestEntity deleted = request(mixed, today.plusDays(2), PackageRequestStatus.OPEN);
        deleted.setDeletedAt(java.time.LocalDateTime.now(ZoneOffset.UTC));
        packageRequestRepository.save(deleted);

        for (UserEntity u : List.of(mixed, ndeye, viewer)) {
            long specCount = packageRequestRepository.count(PackageRequestSpecifications.openOnly()
                    .and(PackageRequestSpecifications.senderIdIn(List.of(u.getId()))));
            assertThat(readModel.findAuthors(PersonNameSearch.normalize(u.getUsername()), null, Set.of(), 8))
                    .extracting(PackageRequestAuthorSearchReadModel.Candidate::openRequestCount)
                    .as("demandes ouvertes de %s", u.getUsername()).containsExactly((int) specCount);
        }
    }

    private JsonNode search(String uid, String role, String q) throws Exception {
        String raw = mockMvc.perform(get("/package-requests/authors/search").param("q", q).with(asUser(uid, role)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results").isArray())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(raw);
    }

    private static RequestPostProcessor asUser(String uid, String role) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority(role))));
    }

    private static List<String> ids(JsonNode body) {
        List<String> ids = new ArrayList<>();
        body.get("results").forEach(r -> ids.add(r.get("userId").asText()));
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

    private PackageRequestEntity request(UserEntity sender, LocalDate desiredDate, PackageRequestStatus status) {
        PackageRequestEntity r = new PackageRequestEntity();
        r.setSenderId(sender.getId());
        r.setDepartureCity("Paris");
        r.setArrivalCity("Dakar");
        r.setDesiredDate(desiredDate);
        r.setDateToleranceDays((short) 3);
        r.setWeightKg(new BigDecimal("5"));
        r.setParcelSize(ParcelSize.SMALL);
        r.setTransportMode(TransportMode.PLANE);
        r.setContentCategory("vetements");
        r.setStatus(status);
        r.setCurrency("EUR");
        r.setNegotiable(true);
        r.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE));
        return packageRequestRepository.save(r);
    }
}
