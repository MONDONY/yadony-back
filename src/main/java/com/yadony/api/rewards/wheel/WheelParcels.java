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
        return jdbc.query("""
                SELECT b.sender_id, a.traveler_id, a.id, b.status
                  FROM bids b JOIN announcements a ON a.id = b.announcement_id WHERE b.id = ?""",
                (rs, i) -> new Parcel(bidId, rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class), "ACCEPTED".equals(rs.getString(4))), bidId).stream().findFirst();
    }

    /** Colis nés d'un fil de négociation. */
    List<UUID> ofThread(UUID threadId) {
        return jdbc.query("SELECT id FROM bids WHERE linked_negotiation_thread_id = ?",
                (rs, i) -> rs.getObject(1, UUID.class), threadId);
    }
}
