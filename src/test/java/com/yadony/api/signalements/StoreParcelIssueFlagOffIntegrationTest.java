package com.yadony.api.signalements;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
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

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Drapeau {@code yadony.company.stores.enabled} éteint : le signalement au guichet est en 404, rien n'est écrit. */
@SpringBootTest(properties = "yadony.company.stores.enabled=false")
@ActiveProfiles("test")
@AutoConfigureMockMvc
class StoreParcelIssueFlagOffIntegrationTest {

    private static final String UID = "uid-parcel-issue-off";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        userRepository.findByFirebaseUid(UID).ifPresent(userRepository::delete);
        UserEntity u = new UserEntity();
        u.setFirebaseUid(UID);
        u.setUsername("parcelissueoff");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        userRepository.save(u);
    }

    @AfterEach
    void tearDown() {
        userRepository.findByFirebaseUid(UID).ifPresent(userRepository::delete);
    }

    @Test
    void parcel_issue_is_404_when_the_flag_is_off() throws Exception {
        UUID bidId = UUID.randomUUID();
        mockMvc.perform(post("/reports/parcel-issue")
                        .with(authentication(new UsernamePasswordAuthenticationToken(UID, null,
                                List.of(new SimpleGrantedAuthority("ROLE_SENDER")))))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bidId\":\"" + bidId + "\",\"reason\":\"PARCEL_DAMAGED\"}"))
                .andExpect(status().isNotFound());
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM reports WHERE target_id = ?", Long.class, bidId);
        assertThat(n).isZero();
    }
}
