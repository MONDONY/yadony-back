package com.yadony.api.rewards.wheel;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Ce que la roue lit d'un colis : ses deux personnes, son trajet, et s'il est confirmé. Lecture directe des
 * tables, comme {@code promo/PromoRedemptionRepository} : aucun service d'un autre paquet n'est injecté.
 */
@Component
class WheelParcels {

    /** {@code confirmed} : accepté et payé selon son rail, pas encore remis ni annulé. */
    record Parcel(UUID bidId, UUID senderId, UUID travelerId, UUID tripId, boolean confirmed) {
    }

    private final JdbcTemplate jdbc;

    WheelParcels(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Parcel> find(UUID bidId) {
        return query(bidId, "");
    }

    private Optional<Parcel> query(UUID bidId, String lock) {
        return jdbc.query("""
                SELECT b.sender_id, a.traveler_id, a.id, b.status
                  FROM bids b JOIN announcements a ON a.id = b.announcement_id WHERE b.id = ?""" + lock,
                (rs, i) -> new Parcel(bidId, rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class), "ACCEPTED".equals(rs.getString(4))), bidId).stream().findFirst();
    }

    /**
     * Le colis s'il est toujours confirmé, sa ligne tenue en partage jusqu'à la fin de la transaction : une
     * annulation en cours est attendue puis vue, une annulation à venir attend et trouvera la série écrite.
     *
     * <p>L'attente d'un verrou est ensuite bornée à 500 ms pour toute la transaction, sous le délai de détection
     * d'interblocage de PostgreSQL (1 s) : certains chemins prennent le compte avant ses colis
     * ({@code CarrierAssignmentService}, suppression de compte). En cas de croisement, c'est donc toujours la roue
     * qui cède, jamais l'autre transaction ; l'appelant recommence.
     */
    Optional<Parcel> lockConfirmed(UUID bidId) {
        jdbc.execute("SET LOCAL lock_timeout = '500ms'");
        return query(bidId, " FOR SHARE OF b").filter(Parcel::confirmed);
    }

    /** Colis nés d'un fil de négociation. */
    List<UUID> ofThread(UUID threadId) {
        return jdbc.query("SELECT id FROM bids WHERE linked_negotiation_thread_id = ?",
                (rs, i) -> rs.getObject(1, UUID.class), threadId);
    }
}
