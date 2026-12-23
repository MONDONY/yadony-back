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

    /**
     * Des chances, de l'une ou l'autre roue, sont nées de ce colis. À lire avant d'ouvrir une transaction pour les
     * annuler : roues éteintes, presque aucun colis n'en a.
     *
     * <p>Aucun octroi en cours n'est manqué. L'octroi tient le colis en partage ({@link #lock}) et y relit son état ;
     * la fin du colis, un UPDATE de la même ligne, est validée avant cette lecture. Soit l'octroi avait le colis
     * d'abord : cet UPDATE l'a attendu, sa série est validée et vue ici. Soit il l'a après : il lit la fin et ne donne
     * rien. Un fait qui ne touche pas la ligne du colis (remboursement après livraison) ne concerne que la roue en or,
     * dont l'état est relu à chaque lecture et dans chaque tour ({@link #standing}).
     */
    boolean hasSeries(UUID bidId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM reward_wheel_series
                                WHERE source IN ('PARCEL_SENT', 'PARCEL_DELIVERED', 'REFEREE_DELIVERED')
                                  AND reference = ?)
                    OR EXISTS (SELECT 1 FROM bids b JOIN reward_wheel_series s ON s.source = 'TRIP_FIRST_PARCEL'
                                  AND s.reference = b.announcement_id::text || ':' || b.id::text WHERE b.id = ?)""",
                Boolean.class, bidId.toString(), bidId));
    }

    /** Comme {@link #hasSeries}, pour la seule roue en or : un litige ne touche pas la roue normale. */
    boolean hasGoldSeries(UUID bidId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM reward_wheel_series "
                + "WHERE source IN ('PARCEL_DELIVERED', 'REFEREE_DELIVERED') AND reference = ?)", Boolean.class,
                bidId.toString()));
    }

    /** Ce qu'un colis livré permet à ses chances : jouer, attendre la fin d'un litige, ou plus rien. */
    enum Standing { CLEAR, DISPUTED, LOST }

    /**
     * État relu en base ; vide si le colis n'existe pas. {@code LOST} : l'argent est revenu à l'expéditeur, en tout
     * ou partie, ou un litige a été tranché contre la livraison, ou une contestation bancaire a été perdue. Il l'emporte sur un autre litige encore ouvert.
     *
     * <p>Un litige de remise réglé avant la livraison n'y change rien : le colis a finalement voyagé. Une modification
     * du colis qui rend un trop-payé ne compte pas non plus : le paiement n'est alors pas {@code REFUNDED}.
     *
     * <p>Contestation bancaire du paiement ({@code chargebacks}) : ouverte, elle vaut un litige ; perdue, la livraison
     * est perdue ; gagnée, elle est sans effet. Une simple demande d'information de la banque close sans contestation
     * ({@code warning_closed}) est enregistrée {@code LOST}, mais rien n'a été repris : sans effet non plus. Aucun
     * événement ne l'annonce à la roue : ses chances suivent parce que cet état est relu à chaque lecture et dans la
     * transaction de chaque tour. Un code DÉJÀ gagné n'est donc pas désactivé par ce chemin, à la différence d'un
     * remboursement ({@link WheelObjectiveService#parcelCancelled}).
     */
    Optional<Standing> standing(UUID bidId) {
        return jdbc.query("""
                SELECT EXISTS (
                    SELECT 1 FROM disputes d WHERE d.bid_id = b.id AND d.deleted_at IS NULL AND d.status = 'RESOLVED'
                       AND (d.resolution_type IN ('RESOLVED_FOR_SENDER', 'REFUND_SENDER', 'PARCEL_NOT_HANDED_OVER')
                            OR d.sender_refund_amount > 0
                            OR d.resolution_type = 'GUARANTEE_PAID' AND d.beneficiary_user_id = b.sender_id)
                       AND NOT (d.type IN ('HANDOVER_DENIED', 'HANDOVER_UNCONFIRMED', 'SENDER_NO_SHOW_CONTESTED',
                                           'SENDER_NO_SHOW_UNCONTESTED')
                                AND EXISTS (SELECT 1 FROM tracking_events t WHERE t.bid_id = b.id
                                               AND t.event_type = 'ARRIVEE'
                                               AND t.scanned_at >= d.resolved_at AT TIME ZONE 'UTC'))
                ) OR EXISTS (
                    SELECT 1 FROM payments p WHERE p.status = 'REFUNDED'
                       AND (p.bid_id = b.id OR p.negotiation_thread_id = b.linked_negotiation_thread_id)
                ) OR EXISTS (
                    SELECT 1 FROM payments p JOIN chargebacks c ON c.payment_id = p.id
                     WHERE (p.bid_id = b.id OR p.negotiation_thread_id = b.linked_negotiation_thread_id)
                       AND p.deleted_at IS NULL AND c.deleted_at IS NULL AND c.status = 'LOST'
                       AND c.outcome IS DISTINCT FROM 'warning_closed'),
                       EXISTS (SELECT 1 FROM disputes d WHERE d.bid_id = b.id AND d.deleted_at IS NULL
                                  AND d.status <> 'RESOLVED')
                    OR EXISTS (
                    SELECT 1 FROM payments p JOIN chargebacks c ON c.payment_id = p.id
                     WHERE (p.bid_id = b.id OR p.negotiation_thread_id = b.linked_negotiation_thread_id)
                       AND p.deleted_at IS NULL AND c.deleted_at IS NULL AND c.status = 'OPEN')
                  FROM bids b WHERE b.id = ?""",
                (rs, i) -> rs.getBoolean(1) ? Standing.LOST : rs.getBoolean(2) ? Standing.DISPUTED : Standing.CLEAR,
                bidId).stream().findFirst();
    }

    /** Un litige de ce type est enregistré pour ce colis, ouvert ou clos. */
    boolean hasDispute(UUID bidId, String type) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM disputes WHERE bid_id = ? AND type = ? AND deleted_at IS NULL)",
                Boolean.class, bidId, type));
    }

    /** Ce compte a un trajet publié, passé ou à venir ; ni brouillon, ni annulé, ni retiré. */
    boolean hasPublishedTrip(UUID userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM announcements WHERE traveler_id = ? "
                + "AND deleted_at IS NULL AND status IN ('ACTIVE', 'FULL', 'IN_PROGRESS', 'COMPLETED'))",
                Boolean.class, userId));
    }

    /** Colis nés d'un fil de négociation. */
    List<UUID> ofThread(UUID threadId) {
        return jdbc.query("SELECT id FROM bids WHERE linked_negotiation_thread_id = ?",
                (rs, i) -> rs.getObject(1, UUID.class), threadId);
    }
}
