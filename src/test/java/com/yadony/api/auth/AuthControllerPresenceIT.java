package com.yadony.api.auth;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Contrat de {@code POST /auth/me/presence}, appelé par l'app et le site Pro toutes les 50 secondes. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AuthControllerPresenceIT {

    @Autowired MockMvc mvc;
    @Autowired UserRepository userRepository;
    @Autowired JdbcTemplate jdbc;

    @Test
    void signal_204SansCorps_etLaPresenceVautMaintenant() throws Exception {
        UserEntity user = persistUser();

        signal(user.getFirebaseUid()).andExpect(status().isNoContent()).andExpect(content().string(""));

        assertThat(userRepository.findById(user.getId()).orElseThrow().getLastSeenAt())
                .isCloseTo(LocalDateTime.now(ZoneOffset.UTC), within(Duration.ofSeconds(30)));
    }

    @Test
    void signalApresUneLonguePause_compteUnRetour() throws Exception {
        UserEntity user = persistUser();
        LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC).minusDays(2).withNano(0);
        jdbc.update("UPDATE users SET last_seen_at = ? WHERE id = ?", before, user.getId());

        signal(user.getFirebaseUid()).andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("SELECT absence_started_at FROM users WHERE id = ?",
                LocalDateTime.class, user.getId())).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT returned_at FROM users WHERE id = ?",
                LocalDateTime.class, user.getId())).isNotNull();
    }

    @Test
    void compteInconnu_204() throws Exception {
        signal("uid-presence-inconnu").andExpect(status().isNoContent());
    }

    @Test
    void sansSession_401() throws Exception {
        mvc.perform(post("/auth/me/presence")).andExpect(status().isUnauthorized());
    }

    private org.springframework.test.web.servlet.ResultActions signal(String uid) throws Exception {
        return mvc.perform(post("/auth/me/presence").with(authentication(new UsernamePasswordAuthenticationToken(
                uid, null, List.of(new SimpleGrantedAuthority("ROLE_SENDER"))))));
    }

    private UserEntity persistUser() {
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-presence-" + UUID.randomUUID());
        u.setFirstName("Awa");
        u.setLastName("Test");
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.PENDING);
        u.setRoles(Set.of(Role.SENDER));
        return userRepository.save(u);
    }
}
