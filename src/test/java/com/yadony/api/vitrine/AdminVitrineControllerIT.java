package com.yadony.api.vitrine;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.account.AdminRole;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.PublicPosterPort;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AdminVitrineControllerIT {

    private static final UUID ADMIN_ID = UUID.randomUUID();

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired VitrinePosterRepository posters;
    @Autowired PublicPosterPort publicPosters;

    @MockBean StorageService storage;
    @SpyBean UserRepository spyUsers;

    private UserEntity user;

    @BeforeEach
    void setUp() {
        posters.deleteAll();
        doAnswer(inv -> spyUsers.findById(inv.getArgument(0))).when(spyUsers).findByIdForUpdate(any());
        when(storage.generatePresignedUrl(anyString(), any(Duration.class)))
                .thenAnswer(inv -> "https://r2.test/" + inv.getArgument(0));
        when(storage.avatarUrl(anyString())).thenAnswer(inv -> "https://r2.test/" + inv.getArgument(0));
        user = new UserEntity();
        user.setFirebaseUid("uid-vitrine-admin-" + UUID.randomUUID());
        user.setUsername("va-" + UUID.randomUUID().toString().substring(0, 8));
        user.setFirstName("Awa");
        user.setLastName("Diallo");
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(new HashSet<>(Set.of(Role.TRAVELER)));
        user.setGpPro(true);
        user = userRepository.saveAndFlush(user);
    }

    private VitrinePosterEntity poster(VitrinePosterStatus status, String key) {
        VitrinePosterEntity p = new VitrinePosterEntity();
        p.setUserId(user.getId());
        p.setStatus(status);
        p.setStorageKey(key);
        p.setFocalY(new BigDecimal("0.300"));
        return posters.saveAndFlush(p);
    }

    private RequestPostProcessor admin(AdminRole role) {
        AdminPrincipal principal = new AdminPrincipal(ADMIN_ID, "admin@yadony.test", role, false, "uid-admin-vitrine");
        List<SimpleGrantedAuthority> authorities = new ArrayList<>(
                role.permissions().stream().map(p -> new SimpleGrantedAuthority(p.name())).toList());
        authorities.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
        return authentication(new UsernamePasswordAuthenticationToken(principal, null, authorities));
    }

    @Test
    void queueListsPendingPosters_withTheLivePoster() throws Exception {
        poster(VitrinePosterStatus.APPROVED, "posters/u/live.jpg");
        VitrinePosterEntity pending = poster(VitrinePosterStatus.PENDING, "posters/u/new.jpg");

        mockMvc.perform(get("/admin/vitrine/posters").param("status", "PENDING").with(admin(AdminRole.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].id").value(pending.getId().toString()))
                .andExpect(jsonPath("$.content[0].userId").value(user.getId().toString()))
                .andExpect(jsonPath("$.content[0].displayName").value("Awa Diallo"))
                .andExpect(jsonPath("$.content[0].imageUrl").value("https://r2.test/posters/u/new.jpg"))
                .andExpect(jsonPath("$.content[0].focalY").value(0.3))
                .andExpect(jsonPath("$.content[0].submittedAt").exists())
                .andExpect(jsonPath("$.content[0].liveImageUrl").value("https://r2.test/posters/u/live.jpg"));
    }

    @Test
    void approve_replacesTheLivePoster_andOnlyTheApprovedOneIsPublic() throws Exception {
        VitrinePosterEntity live = poster(VitrinePosterStatus.APPROVED, "posters/u/live.jpg");
        VitrinePosterEntity pending = poster(VitrinePosterStatus.PENDING, "posters/u/new.jpg");
        assertThat(publicPosters.approvedPoster(user.getId())).get()
                .extracting(PublicPosterPort.PublicPoster::url).isEqualTo("https://r2.test/posters/u/live.jpg");

        mockMvc.perform(post("/admin/vitrine/posters/{id}/approve", pending.getId()).with(admin(AdminRole.ADMIN)))
                .andExpect(status().isNoContent());

        assertThat(posters.findById(live.getId()).orElseThrow().getStatus()).isEqualTo(VitrinePosterStatus.REPLACED);
        VitrinePosterEntity approved = posters.findById(pending.getId()).orElseThrow();
        assertThat(approved.getStatus()).isEqualTo(VitrinePosterStatus.APPROVED);
        assertThat(approved.getReviewedBy()).isEqualTo(ADMIN_ID);
        assertThat(approved.getReviewedAt()).isNotNull();
        verify(storage).deleteQuietly("posters/u/live.jpg");
        assertThat(publicPosters.approvedPoster(user.getId())).get()
                .isEqualTo(new PublicPosterPort.PublicPoster("https://r2.test/posters/u/new.jpg", 0.3));
    }

    @Test
    void pendingPosterIsNeverPublic() {
        poster(VitrinePosterStatus.PENDING, "posters/u/new.jpg");
        poster(VitrinePosterStatus.REJECTED, "posters/u/bad.jpg");

        assertThat(publicPosters.approvedPoster(user.getId())).isEmpty();
    }

    @Test
    void approvedPosterOfAnAccountNoLongerGpPro_isNotPublic() {
        poster(VitrinePosterStatus.APPROVED, "posters/u/live.jpg");
        user.setGpPro(false);
        userRepository.saveAndFlush(user);

        assertThat(publicPosters.approvedPoster(user.getId())).isEmpty();
    }

    @Test
    void reject_recordsTheReason_thenTheOwnerSeesIt() throws Exception {
        VitrinePosterEntity pending = poster(VitrinePosterStatus.PENDING, "posters/u/new.jpg");

        mockMvc.perform(post("/admin/vitrine/posters/{id}/reject", pending.getId()).with(admin(AdminRole.ADMIN))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"PHONE_NUMBER\"}"))
                .andExpect(status().isNoContent());

        VitrinePosterEntity rejected = posters.findById(pending.getId()).orElseThrow();
        assertThat(rejected.getStatus()).isEqualTo(VitrinePosterStatus.REJECTED);
        assertThat(rejected.getRejectReason()).isEqualTo(VitrinePosterRejectReason.PHONE_NUMBER);
        verify(storage).deleteQuietly("posters/u/new.jpg");

        mockMvc.perform(get("/me/vitrine").with(authentication(new UsernamePasswordAuthenticationToken(
                        user.getFirebaseUid(), null, List.of(new SimpleGrantedAuthority("ROLE_TRAVELER"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rejectedPoster.reason").value("PHONE_NUMBER"))
                .andExpect(jsonPath("$.rejectedPoster.reviewedAt").exists())
                .andExpect(jsonPath("$.pendingPoster").value(nullValue()));
    }

    @Test
    void reject_withoutReasonOrWithAnUnknownOne_isRefused() throws Exception {
        VitrinePosterEntity pending = poster(VitrinePosterStatus.PENDING, "posters/u/new.jpg");

        mockMvc.perform(post("/admin/vitrine/posters/{id}/reject", pending.getId()).with(admin(AdminRole.ADMIN))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(post("/admin/vitrine/posters/{id}/reject", pending.getId()).with(admin(AdminRole.ADMIN))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"UGLY\"}"))
                .andExpect(status().is4xxClientError());
        assertThat(posters.findById(pending.getId()).orElseThrow().getStatus()).isEqualTo(VitrinePosterStatus.PENDING);
    }

    @Test
    void alreadyHandledPoster_is409() throws Exception {
        VitrinePosterEntity done = poster(VitrinePosterStatus.REJECTED, "posters/u/bad.jpg");

        mockMvc.perform(post("/admin/vitrine/posters/{id}/approve", done.getId()).with(admin(AdminRole.ADMIN)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("vitrine-poster-not-pending"));
        mockMvc.perform(post("/admin/vitrine/posters/{id}/reject", done.getId()).with(admin(AdminRole.ADMIN))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"OTHER\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("vitrine-poster-not-pending"));
    }

    @Test
    void adminWithoutTheGpProReviewPermission_gets403() throws Exception {
        VitrinePosterEntity pending = poster(VitrinePosterStatus.PENDING, "posters/u/new.jpg");
        RequestPostProcessor support = admin(AdminRole.SUPPORT);

        mockMvc.perform(get("/admin/vitrine/posters").with(support)).andExpect(status().isForbidden());
        mockMvc.perform(post("/admin/vitrine/posters/{id}/approve", pending.getId()).with(support))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/admin/vitrine/posters/{id}/reject", pending.getId()).with(support)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"OTHER\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void travelerIsNotAnAdmin() throws Exception {
        mockMvc.perform(get("/admin/vitrine/posters").with(authentication(new UsernamePasswordAuthenticationToken(
                        user.getFirebaseUid(), null, List.of(new SimpleGrantedAuthority("ROLE_TRAVELER"))))))
                .andExpect(status().isForbidden());
    }

    @Test
    void approve_ownerNoLongerGpPro_is409_andThePosterStaysPending() throws Exception {
        VitrinePosterEntity pending = poster(VitrinePosterStatus.PENDING, "posters/u/new.jpg");
        user.setGpPro(false);
        userRepository.saveAndFlush(user);

        mockMvc.perform(post("/admin/vitrine/posters/{id}/approve", pending.getId()).with(admin(AdminRole.ADMIN)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("vitrine-poster-owner-not-gp-pro"));

        VitrinePosterEntity unchanged = posters.findById(pending.getId()).orElseThrow();
        assertThat(unchanged.getStatus()).isEqualTo(VitrinePosterStatus.PENDING);
        assertThat(unchanged.getReviewedAt()).isNull();
        org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).deleteQuietly(anyString());
    }
}
