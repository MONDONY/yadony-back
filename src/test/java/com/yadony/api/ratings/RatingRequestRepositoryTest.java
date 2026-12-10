package com.yadony.api.ratings;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Mapping et requêtes des demandes d'avis (H2) ; le mapping PostgreSQL est couvert par RatingRequestPostgresMappingIT. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class RatingRequestRepositoryTest {

    @Autowired RatingRequestRepository repository;
    @Autowired RatingRepository ratingRepository;
    @Autowired TestEntityManager em;

    private RatingRequestEntity request(UUID rater, UUID rated, UUID announcement, RatingRequestStatus status,
                                        LocalDateTime expiresAt, UUID... bids) {
        RatingRequestEntity r = new RatingRequestEntity();
        r.setRaterId(rater);
        r.setRatedUserId(rated);
        r.setAnnouncementId(announcement);
        r.setRaterRole(RatingRaterRole.SENDER);
        r.setStatus(status);
        r.setFirstDeliveredAt(expiresAt.minusDays(14));
        r.setLastDeliveredAt(expiresAt.minusDays(14));
        r.setExpiresAt(expiresAt);
        r.setBidIds(Set.of(bids));
        return em.persistAndFlush(r);
    }

    @Test
    @DisplayName("aller-retour : valeurs par défaut et colis liés")
    void roundTrip() {
        UUID rater = UUID.randomUUID(), rated = UUID.randomUUID(), announcement = UUID.randomUUID();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        RatingRequestEntity saved = request(rater, rated, announcement, RatingRequestStatus.PENDING,
                LocalDateTime.now().plusDays(5), a, b);
        em.clear();

        RatingRequestEntity found = repository.findById(saved.getId()).orElseThrow();
        assertThat(found.getStatus()).isEqualTo(RatingRequestStatus.PENDING);
        assertThat(found.getRaterRole()).isEqualTo(RatingRaterRole.SENDER);
        assertThat(found.getReminderCount()).isZero();
        assertThat(found.isOnHold()).isFalse();
        assertThat(found.getRatingId()).isNull();
        assertThat(found.getBidIds()).containsExactlyInAnyOrder(a, b);
    }

    @Test
    @DisplayName("recherche par (noteur, noté, annonce)")
    void findByTriple() {
        UUID rater = UUID.randomUUID(), rated = UUID.randomUUID(), announcement = UUID.randomUUID();
        request(rater, rated, announcement, RatingRequestStatus.PENDING, LocalDateTime.now().plusDays(1));
        em.clear();

        assertThat(repository.findByRaterIdAndRatedUserIdAndAnnouncementId(rater, rated, announcement)).isPresent();
        assertThat(repository.findByRaterIdAndRatedUserIdAndAnnouncementId(rated, rater, announcement)).isEmpty();
    }

    @Test
    @DisplayName("recherche par colis et noteur : une demande par sens pour le même colis")
    void findByBidAndRater() {
        UUID sender = UUID.randomUUID(), traveler = UUID.randomUUID(), announcement = UUID.randomUUID();
        UUID bid = UUID.randomUUID();
        RatingRequestEntity forSender = request(sender, traveler, announcement, RatingRequestStatus.PENDING,
                LocalDateTime.now().plusDays(1), bid);
        RatingRequestEntity forTraveler = request(traveler, sender, announcement, RatingRequestStatus.PENDING,
                LocalDateTime.now().plusDays(1), bid);
        em.clear();

        assertThat(repository.findByBidIdAndRaterId(bid, sender)).get().extracting(RatingRequestEntity::getId)
                .isEqualTo(forSender.getId());
        assertThat(repository.findByBidIdAndRaterId(bid, traveler)).get().extracting(RatingRequestEntity::getId)
                .isEqualTo(forTraveler.getId());
        assertThat(repository.findByBidIdAndRaterId(UUID.randomUUID(), sender)).isEmpty();
    }

    @Test
    @DisplayName("en attente d'un noteur : PENDING non échues, la plus pressée d'abord")
    void pendingForRater() {
        UUID rater = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now();
        RatingRequestEntity later = request(rater, UUID.randomUUID(), UUID.randomUUID(),
                RatingRequestStatus.PENDING, now.plusDays(9));
        RatingRequestEntity sooner = request(rater, UUID.randomUUID(), UUID.randomUUID(),
                RatingRequestStatus.PENDING, now.plusDays(2));
        request(rater, UUID.randomUUID(), UUID.randomUUID(), RatingRequestStatus.DONE, now.plusDays(3));
        request(rater, UUID.randomUUID(), UUID.randomUUID(), RatingRequestStatus.PENDING, now.minusHours(1));
        request(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RatingRequestStatus.PENDING, now.plusDays(1));
        em.clear();

        List<RatingRequestEntity> pending = repository.findPendingForRater(rater, now);
        assertThat(pending).extracting(RatingRequestEntity::getId).containsExactly(sooner.getId(), later.getId());
    }

    @Test
    @DisplayName("les demandes supprimées (soft delete) disparaissent des requêtes")
    void softDeletedIsHidden() {
        UUID rater = UUID.randomUUID(), rated = UUID.randomUUID(), announcement = UUID.randomUUID();
        RatingRequestEntity r = request(rater, rated, announcement, RatingRequestStatus.PENDING,
                LocalDateTime.now().plusDays(1));
        r.softDelete();
        em.persistAndFlush(r);
        em.clear();

        assertThat(repository.findByRaterIdAndRatedUserIdAndAnnouncementId(rater, rated, announcement)).isEmpty();
    }

    @Test
    @DisplayName("note : étiquettes, publication et demande d'origine font l'aller-retour")
    void ratingNewFields() {
        RatingEntity rating = new RatingEntity();
        rating.setRaterId(UUID.randomUUID());
        rating.setRatedUserId(UUID.randomUUID());
        rating.setBidId(UUID.randomUUID());
        rating.setStars(4);
        rating.setTags(List.of("ponctuel", "aimable"));
        LocalDateTime published = LocalDateTime.of(2026, 12, 10, 8, 30);
        rating.setPublishedAt(published);
        UUID requestId = UUID.randomUUID();
        rating.setRatingRequestId(requestId);
        RatingEntity saved = em.persistAndFlush(rating);
        em.clear();

        RatingEntity found = ratingRepository.findById(saved.getId()).orElseThrow();
        assertThat(found.getTags()).containsExactly("ponctuel", "aimable");
        assertThat(found.getPublishedAt()).isEqualTo(published);
        assertThat(found.getRatingRequestId()).isEqualTo(requestId);
    }

    @Test
    @DisplayName("note sans étiquette : liste vide, jamais nulle")
    void ratingWithoutTags() {
        RatingEntity rating = new RatingEntity();
        rating.setRaterId(UUID.randomUUID());
        rating.setRatedUserId(UUID.randomUUID());
        rating.setBidId(UUID.randomUUID());
        rating.setStars(5);
        RatingEntity saved = em.persistAndFlush(rating);
        em.clear();

        RatingEntity found = ratingRepository.findById(saved.getId()).orElseThrow();
        assertThat(found.getTags()).isEmpty();
        assertThat(found.getPublishedAt()).isNull();
    }
}
