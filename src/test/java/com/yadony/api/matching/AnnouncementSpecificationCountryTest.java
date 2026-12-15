package com.yadony.api.matching;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.payments.cash.PaymentMethod;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Filtres {@code departureCountry} et {@code arrivalCountry} de {@code GET /announcements} (lot 3 shopping, A2) :
 * égalité sur les codes pays ISO alpha-2 des trajets, insensible à la casse ; absent ou vide = aucun filtre. Ils
 * changent aussi la clé de cache (deux recherches qui ne diffèrent que par le pays ne partagent rien).
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AnnouncementSpecificationCountryTest {

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired UserRepository userRepository;
    @Autowired CacheManager cacheManager;

    private UUID parisDakar;
    private UUID parisAbidjan;
    private UUID bruxellesDakar;

    @BeforeEach
    void seed() {
        announcementRepository.deleteAll();
        userRepository.deleteAll();
        var cache = cacheManager.getCache("announcements-search");
        if (cache != null) {
            cache.clear();
        }
        UserEntity traveler = new UserEntity();
        traveler.setFirebaseUid("country-traveler");
        traveler.setStatus(UserStatus.ACTIVE);
        traveler.setKycStatus(KycStatus.VERIFIED);
        traveler.setRoles(new HashSet<>(List.of(Role.TRAVELER)));
        UUID travelerId = userRepository.save(traveler).getId();
        parisDakar = trip(travelerId, "Paris", "FR", "Dakar", "SN");
        parisAbidjan = trip(travelerId, "Paris", "FR", "Abidjan", "CI");
        bruxellesDakar = trip(travelerId, "Bruxelles", "BE", "Dakar", "SN");
    }

    @Test
    void departureAndArrivalCountryFilters() throws Exception {
        assertThat(search(null, null)).containsExactlyInAnyOrder(parisDakar, parisAbidjan, bruxellesDakar);
        assertThat(search("FR", null)).containsExactlyInAnyOrder(parisDakar, parisAbidjan);
        assertThat(search(null, "SN")).containsExactlyInAnyOrder(parisDakar, bruxellesDakar);
        // Insensible à la casse, les deux filtres se cumulent.
        assertThat(search("fr", "sn")).containsExactly(parisDakar);
        assertThat(search("BE", "CI")).isEmpty();
        // Vide : aucun filtre.
        assertThat(search(" ", "")).containsExactlyInAnyOrder(parisDakar, parisAbidjan, bruxellesDakar);
    }

    private List<UUID> search(String departureCountry, String arrivalCountry) throws Exception {
        MockHttpServletRequestBuilder request = get("/announcements").param("sortBy", "date").param("size", "50")
                .with(authentication(new UsernamePasswordAuthenticationToken("country-reader", null,
                        List.of(new SimpleGrantedAuthority("ROLE_SENDER")))));
        if (departureCountry != null) {
            request = request.param("departureCountry", departureCountry);
        }
        if (arrivalCountry != null) {
            request = request.param("arrivalCountry", arrivalCountry);
        }
        JsonNode page = objectMapper.readTree(mockMvc.perform(request)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        List<UUID> ids = new ArrayList<>();
        page.get("content").forEach(n -> ids.add(UUID.fromString(n.get("id").asText())));
        return ids;
    }

    private UUID trip(UUID travelerId, String from, String fromCountry, String to, String toCountry) {
        AnnouncementEntity e = new AnnouncementEntity();
        e.setTravelerId(travelerId);
        e.setDepartureCity(from);
        e.setDepartureCountryCode(fromCountry);
        e.setArrivalCity(to);
        e.setArrivalCountryCode(toCountry);
        e.setDepartureDate(LocalDate.now(ZoneOffset.UTC).plusDays(7));
        e.setAvailableKg(new BigDecimal("8"));
        e.setTotalKg(new BigDecimal("8"));
        e.setPricePerKg(new BigDecimal("12"));
        e.setCurrency("EUR");
        e.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.CASH));
        e.setStatus(AnnouncementStatus.ACTIVE);
        e.setTransportMode(TransportMode.PLANE);
        e.setPickupAddressLabel("Test pickup");
        e.setPickupLat(BigDecimal.valueOf(48.8566));
        e.setPickupLng(BigDecimal.valueOf(2.3522));
        e.setDeliveryAddressLabel("Test delivery");
        e.setDeliveryLat(BigDecimal.valueOf(14.6928));
        e.setDeliveryLng(BigDecimal.valueOf(-17.4467));
        return announcementRepository.save(e).getId();
    }
}
