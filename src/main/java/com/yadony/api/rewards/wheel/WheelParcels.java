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

    record Parcel(UUID bidId, UUID senderId, UUID travelerId, UUID tripId, String status) {

        /** Accepté et payé selon son rail, pas encore remis ni annulé. */
        boolean confirmed() {
            return "ACCEPTED".equals(status);
        }

        boolean delivered() {
            return "COMPLETED".equals(status);
        }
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
                        rs.getObject(3, UUID.class), rs.getString(4)), bidId).stream().findFirst();
    }

    /**
     * Le colis relu, sa ligne tenue en partage jusqu'à la fin de la transaction : une annulation ou un litige admin
     * en cours est attendu puis vu, celui à venir attend et trouvera la série écrite.
     *
     * <p>L'attente d'un verrou est ensuite bornée à 500 ms pour toute la transaction, sous le délai de détection
     * d'interblocage de PostgreSQL (1 s) : certains chemins prennent le compte avant ses colis
     * ({@code CarrierAssignmentService}, suppression de compte). En cas de croisement, c'est donc toujours la roue
     * qui cède, jamais l'autre transaction ; l'appelant recommence.
     */
    Optional<Parcel> lock(UUID bidId) {
        jdbc.execute("SET LOCAL lock_timeout = '500ms'");
        return query(bidId, " FOR SHARE OF b");
    }

    /** Un litige de ce colis n'est pas clos. */
    boolean disputed(UUID bidId) {
        return exists("SELECT EXISTS (SELECT 1 FROM disputes WHERE bid_id = ? AND status <> 'RESOLVED' "
                + "AND deleted_at IS NULL)", bidId);
    }

    /**
     * L'argent est revenu à l'expéditeur, en tout ou partie, ou un litige a été tranché contre la livraison. Une
     * modification du colis qui rend un trop-payé ne compte pas : le paiement n'est alors pas {@code REFUNDED}.
     */
    boolean lost(UUID bidId) {
        return exists("""
                SELECT EXISTS (
                    SELECT 1 FROM disputes d WHERE d.bid_id = b.id AND d.deleted_at IS NULL AND d.status = 'RESOLVED'
                       AND (d.resolution_type IN ('RESOLVED_FOR_SENDER', 'REFUND_SENDER', 'PARCEL_NOT_HANDED_OVER')
                            OR d.sender_refund_amount > 0
                            OR d.resolution_type = 'GUARANTEE_PAID' AND d.beneficiary_user_id = b.sender_id)
                ) OR EXISTS (
                    SELECT 1 FROM payments p WHERE p.status = 'REFUNDED'
                       AND (p.bid_id = b.id OR p.negotiation_thread_id = b.linked_negotiation_thread_id))
                  FROM bids b WHERE b.id = ?""", bidId);
    }

    /** Ce compte a un trajet publié, passé ou à venir ; ni brouillon, ni annulé, ni retiré. */
    boolean hasPublishedTrip(UUID userId) {
        return exists("SELECT EXISTS (SELECT 1 FROM announcements WHERE traveler_id = ? AND deleted_at IS NULL "
                + "AND status IN ('ACTIVE', 'FULL', 'IN_PROGRESS', 'COMPLETED'))", userId);
    }

    private boolean exists(String sql, UUID id) {
        return jdbc.query(sql, (rs, i) -> rs.getBoolean(1), id).stream().anyMatch(Boolean::booleanValue);
    }

    /** Colis nés d'un fil de négociation. */
    List<UUID> ofThread(UUID threadId) {
        return jdbc.query("SELECT id FROM bids WHERE linked_negotiation_thread_id = ?",
                (rs, i) -> rs.getObject(1, UUID.class), threadId);
    }
}
