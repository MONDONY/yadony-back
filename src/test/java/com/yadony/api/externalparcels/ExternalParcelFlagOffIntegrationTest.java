package com.yadony.api.externalparcels;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.CompanyTestData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Drapeau {@code yadony.external-parcels.enabled} éteint : les points d'accès répondent 404 {@code feature-disabled}. */
@SpringBootTest(properties = "yadony.external-parcels.enabled=false")
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ExternalParcelFlagOffIntegrationTest {

    private static final String UID = "uid-extparcel-off";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired ExternalParcelRepository parcels;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        CompanyTestData.wipe(jdbc);
        UserEntity u = new UserEntity();
        u.setFirebaseUid(UID);
        u.setUsername("extparceloff");
        u.setFirstName("Off");
        u.setLastName("Test");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        userRepository.saveAndFlush(u);
    }

    @AfterEach
    void wipe() {
        CompanyTestData.wipe(jdbc);
    }

    private static RequestPostProcessor user() {
        return authentication(new UsernamePasswordAuthenticationToken(UID, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    @Test
    void create_flagOff_returns404FeatureDisabled() throws Exception {
        UUID trip = UUID.randomUUID();
        String body = "{\"photoKey\":\"external_parcels/" + trip + "/1.jpg\",\"weightKg\":2,"
                + "\"contentCategory\":\"Vêtements & tissus\",\"senderName\":\"Awa\",\"senderPhone\":\"+33612345678\","
                + "\"recipientName\":\"Moussa\",\"recipientPhone\":\"+221771234567\"}";

        mockMvc.perform(post("/announcements/{id}/external-parcels", trip).with(user())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("feature-disabled"));
        assertThat(parcels.count()).isZero();
    }

    @Test
    void list_share_andPhoto_flagOff_return404FeatureDisabled() throws Exception {
        mockMvc.perform(get("/announcements/{id}/external-parcels", UUID.randomUUID()).with(user()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("feature-disabled"));
        mockMvc.perform(get("/external-parcels/{id}/share", UUID.randomUUID()).with(user()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("feature-disabled"));
        mockMvc.perform(multipart("/external-parcels/photos")
                        .file(new MockMultipartFile("file", "a.jpg", "image/jpeg", new byte[] {1}))
                        .param("announcementId", UUID.randomUUID().toString()).with(user()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("feature-disabled"));
    }

    @Test
    void myParcels_andClaim_flagOff_return404FeatureDisabled() throws Exception {
        mockMvc.perform(get("/me/external-parcels").with(user()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("feature-disabled"));
        mockMvc.perform(post("/me/external-parcels/claim").with(user()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"trackingNumber\":\"DON-ABCD1234\"}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("feature-disabled"));
    }

    /** Page publique {@code /c/{token}} : drapeau éteint, 404 {@code feature-disabled} même pour un navigateur (Accept HTML). */
    @Test
    void page_flagOff_returns404() throws Exception {
        String token = "A".repeat(43);

        mockMvc.perform(get("/c/{token}", token))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("feature-disabled"));
        mockMvc.perform(get("/c/{token}", token).accept("text/html,application/xhtml+xml,*/*;q=0.8"))
                .andExpect(status().isNotFound());
    }
}
