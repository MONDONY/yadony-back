package com.yadony.api.matching.events;

import java.util.List;
import java.util.UUID;

/**
 * Published by AnnouncementService#markArrived when the traveler confirms
 * arrival at destination for a trip. Carries one target per active bid so
 * that notifications/ and messaging/ can act per-parcel without re-querying
 * the trip.
 *
 * <p>Aussi publié pour un seul colis lu au magasin d'arrivée ({@link #singleParcel}) : {@link #isWholeTrip()} est alors
 * faux, et seul ce colis est arrivé. Les colis hors Yadony ne suivent que l'arrivée de tout le trajet.
 */
public class TripArrivedEvent {

    private final UUID announcementId;
    private final List<BidTarget> targets;
    private final boolean wholeTrip;

    /** Arrivée de tout le trajet (« Je suis arrivé », avec ou sans magasin d'arrivée). */
    public TripArrivedEvent(UUID announcementId, List<BidTarget> targets) {
        this(announcementId, targets, true);
    }

    private TripArrivedEvent(UUID announcementId, List<BidTarget> targets, boolean wholeTrip) {
        this.announcementId = announcementId;
        this.targets = targets;
        this.wholeTrip = wholeTrip;
    }

    /** Arrivée d'un seul colis, lu au magasin d'arrivée : ne dit rien des autres colis du trajet. */
    public static TripArrivedEvent singleParcel(UUID announcementId, BidTarget target) {
        return new TripArrivedEvent(announcementId, List.of(target), false);
    }

    public UUID getAnnouncementId() { return announcementId; }
    public List<BidTarget> getTargets() { return targets; }
    public boolean isWholeTrip() { return wholeTrip; }

    /**
     * @param recipientName     nom saisi par l'expéditeur pour le destinataire (peut être null), pour le push
     * @param recipientIsSender l'expéditeur retire lui-même le colis (voir RecipientIsSender)
     */
    public record BidTarget(UUID bidId, UUID senderId, String recipientName, boolean recipientIsSender) {
        /** Sans destinataire connu : texte « votre destinataire ». */
        public BidTarget(UUID bidId, UUID senderId) {
            this(bidId, senderId, null, false);
        }
    }
}
