package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.PublicNameFormatter;
import com.yadony.api.company.port.BidsAtStore;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.reception.BidRecipientLinkRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/**
 * Les colis Yadony du guichet d'un magasin ({@link BidsAtStore}, défini dans {@code company/}) : lecture seule, par les
 * dépôts des offres, des trajets et du suivi. Les personnes sortent en prénom et initiale ; le destinataire n'est pas
 * rendu s'il a refusé le colis ({@code ReceptionLinkStatus#hidesRecipientFromTraveler}, même règle que « Colis du
 * magasin »). Aucun montant, aucun téléphone.
 */
@Component
public class BidsAtStoreAdapter implements BidsAtStore {

    private final BidRepository bids;
    private final AnnouncementRepository announcements;
    private final UserRepository users;
    private final BidRecipientLinkRepository receptionLinks;
    private final TrackingEventRepository events;

    BidsAtStoreAdapter(BidRepository bids, AnnouncementRepository announcements, UserRepository users,
                       BidRecipientLinkRepository receptionLinks, TrackingEventRepository events) {
        this.bids = bids;
        this.announcements = announcements;
        this.users = users;
        this.receptionLinks = receptionLinks;
        this.events = events;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<BidAtStore> byId(UUID bidId) {
        return bidId == null ? Optional.empty() : bids.findById(bidId).flatMap(this::view);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<BidAtStore> byTrackingNumber(String normalized) {
        return normalized == null || normalized.isBlank() ? Optional.empty()
                : bids.findByTrackingNumber(normalized).flatMap(this::view);
    }

    private Optional<BidAtStore> view(BidEntity bid) {
        return announcements.findById(bid.getAnnouncementId()).map(trip -> toView(bid, trip));
    }

    private BidAtStore toView(BidEntity bid, AnnouncementEntity trip) {
        String sender = users.findById(bid.getSenderId()).map(UserEntity::publicDisplayName)
                .orElse(PublicNameFormatter.UNKNOWN);
        boolean declined = receptionLinks.findByBidId(bid.getId())
                .map(l -> l.getStatus().hidesRecipientFromTraveler()).orElse(false);
        String recipientName = bid.getRecipientName();
        String recipient = declined || recipientName == null || recipientName.isBlank() ? null
                : PublicNameFormatter.shortName(recipientName);
        return new BidAtStore(bid.getId(), bid.getTrackingNumber(), bid.getStatus().name(), trip.getId(),
                trip.getTravelerId(), trip.getDepartureStoreId(), trip.getArrivalStoreId(),
                trip.getDepartureCity() + " → " + trip.getArrivalCity(), sender, recipient,
                events.existsByBidIdAndEventType(bid.getId(), TrackingEventType.TRANSIT),
                events.existsByBidIdAndEventType(bid.getId(), TrackingEventType.STORE_ARRIVAL));
    }
}
