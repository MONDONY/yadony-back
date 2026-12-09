package com.yadony.api.vitrine;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class VitrineControllerIT {

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired VitrinePosterRepository posters;

    @MockBean StorageService storage;
    @SpyBean UserRepository spyUsers;

    private UserEntity user;
    private String uid;
    private final AtomicInteger keys = new AtomicInteger();

    @BeforeEach
    void setUp() {
        posters.deleteAll();
        // H2 ne connaît pas « FOR NO KEY UPDATE » : le verrou devient une lecture simple.
        doAnswer(inv -> spyUsers.findById(inv.getArgument(0))).when(spyUsers).findByIdForUpdate(any());
        when(storage.avatarUrl(anyString())).thenAnswer(inv -> "https://r2.test/" + inv.getArgument(0));
        uid = "uid-vitrine-" + UUID.randomUUID();
        user = new UserEntity();
        user.setFirebaseUid(uid);
        user.setUsername("vit-" + UUID.randomUUID().toString().substring(0, 8));
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(new HashSet<>(Set.of(Role.TRAVELER)));
        user.setGpPro(true);
        user = userRepository.saveAndFlush(user);
        when(storage.storeImage(any(), any()))
                .thenAnswer(inv -> "posters/" + user.getId() + "/p" + keys.incrementAndGet() + ".jpg");
    }

    private RequestPostProcessor auth() {
        return authentication(new UsernamePasswordAuthenticationToken(
                uid, null, List.of(new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private static MockMultipartFile image() {
        return new MockMultipartFile("file", "a.jpg", "image/jpeg", new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF});
    }

    @Test
    void emptyVitrine_writesTheFourKeysAsNull() throws Exception {
        mockMvc.perform(get("/me/vitrine").with(auth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasKey("tagline")))
                .andExpect(jsonPath("$.tagline").value(nullValue()))
                .andExpect(jsonPath("$.livePoster").value(nullValue()))
                .andExpect(jsonPath("$.pendingPoster").value(nullValue()))
                .andExpect(jsonPath("$.rejectedPoster").value(nullValue()));
    }

    @Test
    void notGpPro_gets403OnEveryRoute() throws Exception {
        user.setGpPro(false);
        userRepository.saveAndFlush(user);

        mockMvc.perform(get("/me/vitrine").with(auth()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("vitrine-gp-pro-only"));
        mockMvc.perform(multipart("/me/vitrine/poster").file(image()).param("focalY", "0.5").with(auth()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("vitrine-gp-pro-only"));
        mockMvc.perform(put("/me/vitrine/tagline").with(auth()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tagline\":\"Bonjour\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("vitrine-gp-pro-only"));
    }

    @Test
    void secondPoster_replacesThePendingOne_andDeletesItsFile() throws Exception {
        String first = "posters/" + user.getId() + "/p1.jpg";
        mockMvc.perform(multipart("/me/vitrine/poster").file(image()).param("focalY", "0.2").with(auth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pendingPoster.url").value("https://r2.test/" + first))
                .andExpect(jsonPath("$.pendingPoster.focalY").value(0.2))
                .andExpect(jsonPath("$.pendingPoster.submittedAt").exists())
                .andExpect(jsonPath("$.livePoster").value(nullValue()));

        mockMvc.perform(multipart("/me/vitrine/poster").file(image()).param("focalY", "0.7").with(auth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pendingPoster.url").value("https://r2.test/posters/" + user.getId() + "/p2.jpg"))
                .andExpect(jsonPath("$.pendingPoster.focalY").value(0.7));

        assertThat(posters.findAll()).extracting(VitrinePosterEntity::getStatus)
                .containsExactlyInAnyOrder(VitrinePosterStatus.REPLACED, VitrinePosterStatus.PENDING);
        verify(storage).deleteQuietly(first);
    }

    @Test
    void posterWithoutFocalY_isCentered() throws Exception {
        mockMvc.perform(multipart("/me/vitrine/poster").file(image()).with(auth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pendingPoster.focalY").value(0.5));
    }

    @Test
    void posterWithAFocalOutOfRange_is422() throws Exception {
        mockMvc.perform(multipart("/me/vitrine/poster").file(image()).param("focalY", "1.5").with(auth()))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("vitrine-focal-y-invalid"));
    }

    @Test
    void tagline_isSaved_thenCleared() throws Exception {
        mockMvc.perform(put("/me/vitrine/tagline").with(auth()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tagline\":\"  Paris Dakar chaque semaine \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tagline").value("Paris Dakar chaque semaine"));
        assertThat(userRepository.findById(user.getId()).orElseThrow().getTagline())
                .isEqualTo("Paris Dakar chaque semaine");

        mockMvc.perform(put("/me/vitrine/tagline").with(auth()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tagline\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tagline").value(nullValue()));
        assertThat(userRepository.findById(user.getId()).orElseThrow().getTagline()).isNull();
    }

    @Test
    void tagline_withALinkOrANumber_is422() throws Exception {
        mockMvc.perform(put("/me/vitrine/tagline").with(auth()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tagline\":\"Voir www.gp.fr\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("vitrine-tagline-contact"));
        mockMvc.perform(put("/me/vitrine/tagline").with(auth()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tagline\":\"WhatsApp 77 123 45 67\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("vitrine-tagline-contact"));
        mockMvc.perform(put("/me/vitrine/tagline").with(auth()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tagline\":\"" + "a".repeat(41) + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("vitrine-tagline-too-long"));
        assertThat(userRepository.findById(user.getId()).orElseThrow().getTagline()).isNull();
    }
}
