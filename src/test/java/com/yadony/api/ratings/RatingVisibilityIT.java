package com.yadony.api.ratings;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.account.AdminRole;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.gppro.GpProReviewEvaluator;
import com.yadony.api.gppro.GpProReviewReason;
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

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Une note non publiée (double aveugle en cours) n'existe pour personne sauf l'équipe : ni liste, ni répartition,
 * ni moyenne, ni réexamen GP Pro. L'admin, lui, voit tout.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class RatingVisibilityIT {

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired RatingRepository ratingRepository;
    @Autowired RatingService ratingService;
    @Autowired GpProReviewEvaluator gpProReviewEvaluator;

    private UserEntity traveler;
    private UserEntity viewer;

    @BeforeEach
    void setUp() {
        traveler = persistUser("Moussa", Role.TRAVELER);
        viewer = persistUser("Awa", Role.SENDER);
    }

    private UserEntity persistUser(String first, Role role) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("rating-visibility-it-" + UUID.randomUUID());
        user.setFirstName(first);
        user.setLastName("Diallo");
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(Set.of(role));
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private RatingEntity persistRating(UUID ratedId, int stars, boolean published) throws InterruptedException {
        RatingEntity r = new RatingEntity();
        r.setRaterId(UUID.randomUUID());
        r.setRatedUserId(ratedId);
        r.setBidId(UUID.randomUUID());
        r.setStars(stars);
        r.setComment("avis " + stars);
        r.setPublishedAt(published ? LocalDateTime.now(ZoneOffset.UTC) : null);
        RatingEntity saved = ratingRepository.saveAndFlush(r);
        Thread.sleep(5); // createdAt strictement croissant : le tri « les plus récentes » est déterministe
        return saved;
    }

    private static UsernamePasswordAuthenticationToken as(UserEntity user, String role) {
        return new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private static UsernamePasswordAuthenticationToken admin() {
        var principal = new AdminPrincipal(UUID.randomUUID(), "admin@yadony.com", AdminRole.ADMIN, false, "uid");
        var all = new ArrayList<SimpleGrantedAuthority>();
        AdminRole.ADMIN.permissions().forEach(p -> all.add(new SimpleGrantedAuthority(p.name())));
        all.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
        return new UsernamePasswordAuthenticationToken(principal, null, all);
    }

    @Test
    @DisplayName("GET /ratings/user/{id} : la note cachée n'est ni dans la liste, ni dans la répartition, ni dans le compte")
    void publicList_ignoresUnpublished() throws Exception {
        persistRating(traveler.getId(), 5, true);
        persistRating(traveler.getId(), 4, true);
        persistRating(traveler.getId(), 1, false);

        mockMvc.perform(get("/ratings/user/" + traveler.getId()).with(authentication(as(viewer, "SENDER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ratingCount").value(2))
                .andExpect(jsonPath("$.ratings", hasSize(2)))
                .andExpect(jsonPath("$.ratings[?(@.stars == 1)]").isEmpty())
                .andExpect(jsonPath("$.distribution['1']").value(0))
                .andExpect(jsonPath("$.distribution['4']").value(1))
                .andExpect(jsonPath("$.distribution['5']").value(1));
    }

    @Test
    @DisplayName("GET /ratings/me/received : le noté ne voit pas sa propre note cachée")
    void myReceived_ignoresUnpublished() throws Exception {
        persistRating(traveler.getId(), 5, true);
        persistRating(traveler.getId(), 2, false);

        mockMvc.perform(get("/ratings/me/received").with(authentication(as(traveler, "TRAVELER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ratingCount").value(1))
                .andExpect(jsonPath("$.ratings", hasSize(1)))
                .andExpect(jsonPath("$.ratings[0].stars").value(5))
                .andExpect(jsonPath("$.distribution['2']").value(0));
    }

    @Test
    @DisplayName("recalcul de la moyenne : users.average_rating et rating_count ignorent la note cachée")
    void average_ignoresUnpublished() throws Exception {
        persistRating(traveler.getId(), 5, true);
        persistRating(traveler.getId(), 3, true);
        persistRating(traveler.getId(), 1, false);

        ratingService.recalculateAverageRating(traveler.getId());

        UserEntity reloaded = userRepository.findById(traveler.getId()).orElseThrow();
        assertThat(reloaded.getRatingCount()).isEqualTo(2);
        assertThat(reloaded.getAverageRating()).isEqualByComparingTo("4.00");
    }

    @Test
    @DisplayName("réexamen GP Pro : cinq notes basses cachées ne déclenchent pas LOW_RATING")
    void gpProReview_ignoresUnpublished() throws Exception {
        for (int i = 0; i < 5; i++) persistRating(traveler.getId(), 5, true);
        for (int i = 0; i < 5; i++) persistRating(traveler.getId(), 1, false);

        assertThat(ratingRepository.findRecentIncludedRatings(traveler.getId()))
                .hasSize(5).allMatch(r -> r.getStars() == 5);
        assertThat(gpProReviewEvaluator.reasonsFor(traveler, LocalDate.now()))
                .doesNotContain(GpProReviewReason.LOW_RATING);

        // Une fois publiées, les mêmes notes comptent.
        ratingRepository.findAll().stream()
                .filter(r -> traveler.getId().equals(r.getRatedUserId()) && r.getPublishedAt() == null)
                .forEach(r -> {
                    r.setPublishedAt(LocalDateTime.now(ZoneOffset.UTC));
                    ratingRepository.saveAndFlush(r);
                });
        assertThat(gpProReviewEvaluator.reasonsFor(traveler, LocalDate.now()))
                .contains(GpProReviewReason.LOW_RATING);
    }

    @Test
    @DisplayName("GET /admin/ratings : l'admin liste tout, avec published")
    void adminList_showsEverythingWithPublishedFlag() throws Exception {
        RatingEntity hidden = persistRating(traveler.getId(), 1, false);
        RatingEntity visible = persistRating(traveler.getId(), 5, true);

        mockMvc.perform(get("/admin/ratings").param("size", "200").with(authentication(admin())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[?(@.id == '" + hidden.getId() + "')].published").value(false))
                .andExpect(jsonPath("$.content[?(@.id == '" + visible.getId() + "')].published").value(true));
    }
}
