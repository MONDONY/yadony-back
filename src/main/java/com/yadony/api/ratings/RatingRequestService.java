package com.yadony.api.ratings;

import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Naissance des demandes d'avis. Chaque livraison crée, ou complète, deux demandes : l'expéditeur note le
 * voyageur, le voyageur note l'expéditeur. Une demande par (noteur, noté, annonce) : les colis suivants de la
 * même paire sur le même trajet s'y ajoutent et repoussent l'échéance (dernière livraison + 14 jours).
 */
@Service
public class RatingRequestService {

    /** Délai laissé au noteur après la dernière livraison de la paire. */
    static final int DEADLINE_DAYS = 14;

    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final RatingRequestRepository requestRepository;
    private final DisputeRepository disputeRepository;
    private final RatingRepository ratingRepository;

    public RatingRequestService(BidRepository bidRepository, AnnouncementRepository announcementRepository,
                                RatingRequestRepository requestRepository, DisputeRepository disputeRepository,
                                RatingRepository ratingRepository) {
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.requestRepository = requestRepository;
        this.disputeRepository = disputeRepository;
        this.ratingRepository = ratingRepository;
    }

    /**
     * Enregistre la livraison d'un colis dans les deux demandes de sa paire (créées au besoin). Idempotent : un
     * colis déjà lié à la demande ne change rien. Transaction propre : si l'index unique refuse une création
     * concurrente, l'appelant peut rejouer l'appel sans que sa propre transaction soit abîmée.
     *
     * @param deliveredAt date de livraison en UTC
     * @return les demandes concernées (vide si le colis ou son trajet est introuvable)
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<RatingRequestEntity> recordDelivery(UUID bidId, LocalDateTime deliveredAt) {
        var bid = bidRepository.findById(bidId).orElse(null);
        if (bid == null) {
            return List.of();
        }
        return recordFor(bid, bidId, deliveredAt);
    }

    /**
     * Comme {@link #recordDelivery(UUID, LocalDateTime)}, la date de livraison étant lue sur le colis dans la même
     * transaction (l'écouteur de livraison n'a ainsi pas besoin de sa propre transaction ni de sa propre lecture).
     * {@code DeliveredAtListener} écoute le même événement sans ordre garanti : sa date peut ne pas être posée, on
     * prend alors maintenant, en UTC.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<RatingRequestEntity> recordDelivery(UUID bidId) {
        var bid = bidRepository.findById(bidId).orElse(null);
        if (bid == null) {
            return List.of();
        }
        LocalDateTime deliveredAt = bid.getDeliveredAt() != null
                ? bid.getDeliveredAt() : LocalDateTime.now(ZoneOffset.UTC);
        return recordFor(bid, bidId, deliveredAt);
    }

    private List<RatingRequestEntity> recordFor(com.yadony.api.matching.BidEntity bid, UUID bidId,
                                                LocalDateTime deliveredAt) {
        var announcement = announcementRepository.findById(bid.getAnnouncementId()).orElse(null);
        if (announcement == null) {
            return List.of();
        }
        UUID senderId = bid.getSenderId();
        UUID travelerId = announcement.getTravelerId();
        if (senderId == null || travelerId == null || senderId.equals(travelerId)) {
            return List.of();
        }

        List<RatingRequestEntity> requests = new ArrayList<>(2);
        requests.add(record(senderId, travelerId, bid.getAnnouncementId(), RatingRaterRole.SENDER, bidId, deliveredAt));
        requests.add(record(travelerId, senderId, bid.getAnnouncementId(), RatingRaterRole.TRAVELER, bidId, deliveredAt));
        return requests;
    }

    private RatingRequestEntity record(UUID raterId, UUID ratedUserId, UUID announcementId, RatingRaterRole role,
                                       UUID bidId, LocalDateTime deliveredAt) {
        requestRepository.lockByTriple(raterId, ratedUserId, announcementId);
        RatingRequestEntity request = requestRepository
                .findByRaterIdAndRatedUserIdAndAnnouncementId(raterId, ratedUserId, announcementId)
                .orElse(null);
        if (request == null) {
            request = new RatingRequestEntity();
            request.setRaterId(raterId);
            request.setRatedUserId(ratedUserId);
            request.setAnnouncementId(announcementId);
            request.setRaterRole(role);
            request.setStatus(RatingRequestStatus.PENDING);
            request.setFirstDeliveredAt(deliveredAt);
            request.setLastDeliveredAt(deliveredAt);
            request.setExpiresAt(deliveredAt.plusDays(DEADLINE_DAYS));
            request.getBidIds().add(bidId);
            request.setOnHold(hasOpenDispute(bidId));
            request = requestRepository.saveAndFlush(request);
            return closeIfAlreadyRated(request);
        }
        if (!request.getBidIds().add(bidId)) {
            return request; // colis déjà compté : rejeu de l'événement
        }
        if (hasOpenDispute(bidId)) {
            request.setOnHold(true); // litige déjà ouvert sur ce colis : la demande attend sa résolution
        }
        if (request.getStatus() != RatingRequestStatus.DONE) {
            // Avis déjà donné : le colis rejoint la demande sans rouvrir d'échéance. Sinon (en attente ou échue),
            // le nouveau colis repousse l'échéance et rouvre une demande échue.
            if (deliveredAt.isAfter(request.getLastDeliveredAt())) {
                request.setLastDeliveredAt(deliveredAt);
            }
            if (deliveredAt.isBefore(request.getFirstDeliveredAt())) {
                request.setFirstDeliveredAt(deliveredAt);
            }
            request.setExpiresAt(request.getLastDeliveredAt().plusDays(DEADLINE_DAYS));
            if (request.getStatus() == RatingRequestStatus.EXPIRED) {
                // Demande rouverte : nouveau cycle de rappels. Une demande en attente simplement prolongée garde
                // ses compteurs (pas de rappel supplémentaire par trajet). onHold n'est levé que par la résolution du litige.
                request.setReminderCount((short) 0);
                request.setLastReminderAt(null);
            }
            request.setStatus(RatingRequestStatus.PENDING);
        }
        request = requestRepository.saveAndFlush(request);
        return closeIfAlreadyRated(request);
    }

    /**
     * Le noteur a déjà un avis sur un colis de la demande (ancien écran, avis posé avant la demande) : la demande
     * naît ou passe {@code DONE}, liée à cet avis, qui pointe à son tour vers elle. Sans cela elle resterait à
     * donner, et la soumission buterait sur l'index « un avis par colis et par noteur » (500).
     */
    private RatingRequestEntity closeIfAlreadyRated(RatingRequestEntity request) {
        if (request.getStatus() == RatingRequestStatus.DONE) {
            return request;
        }
        RatingEntity existing = ratingRepository.findByBidIdIn(request.getBidIds()).stream()
                .filter(r -> request.getRaterId().equals(r.getRaterId())
                        && request.getRatedUserId().equals(r.getRatedUserId()))
                .findFirst()
                .orElse(null);
        if (existing == null) {
            return request;
        }
        request.setStatus(RatingRequestStatus.DONE);
        request.setRatingId(existing.getId());
        RatingRequestEntity saved = requestRepository.saveAndFlush(request);
        if (existing.getRatingRequestId() == null) {
            existing.setRatingRequestId(saved.getId());
            ratingRepository.save(existing);
        }
        return saved;
    }

    private boolean hasOpenDispute(UUID bidId) {
        return disputeRepository.existsByBidIdAndStatusNot(bidId, DisputeTypes.STATUS_RESOLVED);
    }
}
