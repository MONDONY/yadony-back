package com.yadony.api.dac7;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Lecture SQL, seule, des montants versés aux voyageurs pour DAC7. Même choix que
 * {@code payments.overview.MoneyOverviewReadModel} : les données vivent dans plusieurs paquets (paiements,
 * colis, suppléments, modifications, fils de négociation, bons de parrainage) et CLAUDE.md interdit d'injecter leurs
 * services ici ; un événement ne convient pas à une lecture synchrone. Aucune écriture, aucune règle métier recopiée :
 * les prédicats reprennent ceux des écrans d'argent, du versement et de la sonde d'intégrité.
 *
 * <p>NE PAS remplacer par {@code FiscalExportService} : il additionne {@code amount} sans regarder la devise et ignore
 * les espèces.
 *
 * <p>Dates : les colonnes sans fuseau ({@code bids.delivered_at}, {@code paid_out_at}, {@code refunded_at},
 * {@code payment_splits.completed_at}) sont écrites en UTC par l'application et lues {@code AT TIME ZONE 'UTC'}, comme
 * le fait {@code MoneyInvariants}. Les colis et trajets supprimés ne sont PAS écartés : l'argent versé reste un fait
 * fiscal ; seuls les paiements, suppléments et modifications supprimés le sont, comme le font leurs entités.
 */
@Component
public class Dac7ReportReadModel {

    /** Paquets de la clause {@code IN} : un paramètre JDBC par identifiant, borné. */
    static final int IN_CHUNK = 500;

    /**
     * Une ligne versée au voyageur.
     *
     * @param net               contrepartie nette de la commission retenue, dans la devise d'origine
     * @param commission        commission retenue par Yadony ; {@code null} si elle est introuvable
     * @param paidAt            versement (carte, mobile money), fin du partage admin, ou livraison (espèces)
     * @param countsAsOperation vrai pour un colis payé (paiement ou espèces), faux pour un supplément ou une modification
     * @param dateEstimated     vrai si la date retenue (remise, ou livraison pour une commande en ligne payée en espèces
     *                          à la livraison) n'est pas connue et que la dernière mise à jour du colis la remplace
     * @param deliveryFallback  vrai pour un colis ordinaire en espèces sans remise confirmée dans l'app (scan de départ) :
     *                          la date de livraison la remplace (BOI-INT-AEA-30-40 : mise à disposition), choix à noter.
     *                          Jamais pour une commande en ligne payée à la livraison, datée de la livraison par règle
     */
    public record OperationRow(Dac7Source source, UUID sourceId, UUID travelerId, String rail, String currency,
                               BigDecimal net, BigDecimal commission, Instant paidAt, boolean countsAsOperation,
                               boolean dateEstimated, boolean deliveryFallback) {

        public OperationRow(Dac7Source source, UUID sourceId, UUID travelerId, String rail, String currency,
                            BigDecimal net, BigDecimal commission, Instant paidAt, boolean countsAsOperation,
                            boolean dateEstimated) {
            this(source, sourceId, travelerId, rail, currency, net, commission, paidAt, countsAsOperation,
                    dateEstimated, false);
        }
    }

    /**
     * Un remboursement à l'expéditeur, une ligne par remboursement (les remboursements partiels successifs sont
     * séparés, chacun à sa date).
     *
     * @param amount              montant de CE remboursement, dans la devise d'origine
     * @param refundDateEstimated vrai si la date vient de la dernière mise à jour du paiement, faute d'audit
     * @param afterRelease        vrai si le remboursement a eu lieu après le versement au voyageur
     * @param reimbursedAt        date à laquelle Yadony a repris l'argent au voyageur (transfert Stripe annulé, audit
     *                            {@code TRANSFER_REVERSED}, la plus ancienne) ; nul sinon : Yadony rembourse alors
     *                            l'expéditeur sur ses fonds et le voyageur GARDE l'argent (aucune autre reprise
     *                            n'existe dans le code)
     * @param paymentAmount       montant brut du paiement remboursé (ce que l'expéditeur a payé) ; nul hors paiement
     * @param paymentNet          part du voyageur dans ce paiement (brut moins commission) ; nul hors paiement
     */
    public record RefundRow(Dac7Source source, UUID sourceId, UUID travelerId, String currency, BigDecimal amount,
                            Instant operationPaidAt, Instant refundedAt, boolean refundDateEstimated,
                            boolean afterRelease, Instant reimbursedAt, BigDecimal paymentAmount,
                            BigDecimal paymentNet) {

        public RefundRow(Dac7Source source, UUID sourceId, UUID travelerId, String currency, BigDecimal amount,
                         Instant operationPaidAt, Instant refundedAt, boolean refundDateEstimated,
                         boolean afterRelease) {
            this(source, sourceId, travelerId, currency, amount, operationPaidAt, refundedAt, refundDateEstimated,
                    afterRelease, null, null, null);
        }

        public boolean travelerReimbursed() {
            return reimbursedAt != null;
        }

        /**
         * Part du remboursement qui porte sur ce que le voyageur a reçu : le remboursement est calculé sur le brut payé
         * par l'expéditeur (commission comprise), le voyageur n'a reçu que le net, et un transfert annulé ne lui reprend
         * pas plus que ce net. Au prorata du net sur le brut ; sans brut connu, le montant entier.
         */
        public BigDecimal travelerShare() {
            if (paymentAmount == null || paymentNet == null || paymentAmount.signum() <= 0) {
                return amount;
            }
            BigDecimal share = amount.multiply(paymentNet).divide(paymentAmount, 10, java.math.RoundingMode.HALF_UP);
            return share.min(paymentNet);
        }
    }

    /** Colis en espèces remis dans la fenêtre mais pas encore livré : encore non déclarable, à ne pas oublier. */
    public record CashInFlightRow(UUID bidId, UUID travelerId, String currency, Instant handedOverAt) {
    }

    /** Partage admin décidé dont le versement au voyageur n'est pas terminé. */
    public record PendingSplitRow(UUID paymentId, UUID travelerId, String currency, BigDecimal travelerPayout,
                                  BigDecimal commission, String status, Instant decidedAt) {
    }

    /**
     * Ce qu'il faut savoir d'un voyageur pour son statut DAC7, sans aucune donnée d'identité ni le NIF : seulement leur
     * présence.
     */
    public record TravelerRow(UUID travelerId, String country, String travelerStatus, String businessCountry,
                              String frozenResidenceCountry, boolean taxInfoProvided, boolean identityComplete) {
    }

    /**
     * 1. Carte et mobile money : paiement RELEASED, daté de {@code escrow_released_at}. Net = montant moins commission,
     * plus la part de commission rendue par le bon de parrainage du VOYAGEUR ({@code commission_vouchers} consommé sur
     * le colis, comme {@code ReleaseNetCalculator}), qui n'est donc pas de la commission retenue. Partage admin : compté
     * seulement une fois terminé (COMPLETED) et si le voyageur reçoit quelque chose, daté de sa fin, net = part du
     * voyageur, commission acquise, sans bon ; un partage tranché à 0 pour le voyageur n'est pas une opération.
     * Voyageur : celui du trajet du colis, ou celui du fil de négociation ; colis du bon : celui du paiement, sinon le
     * colis matérialisé du fil.
     * 2. Espèces : colis CASH livré (COMPLETED), daté de la REMISE confirmée dans l'app (premier scan DEPART, heure
     * hors ligne si elle existe), à défaut de la livraison (repli noté), puis de la dernière mise à jour du colis
     * (repli signalé) ; un colis annulé avant la remise n'est jamais COMPLETED, donc jamais déclaré. Devise du
     * COLIS, sauf pour un colis au net négocié sur un fil : celle du fil, où ce net est fixé. Net = net négocié, sinon poids × prix
     * au kilo du trajet plus les articles de la grille (même base que {@code CashCommissionService}). Commission
     * prélevée au voyageur : {@code cash_commission_charged_amount}, sinon celle du fil (audit
     * {@code CASH_COMMISSION_CHARGED}, seule trace de ce montant), sinon brut moins net négociés, sinon inconnue.
     * 3 et 4. Suppléments et modifications : en ligne, une fois versés ({@code paid_out_at}) ; en espèces, payés (PAID)
     * ou acceptés et colis livré, datés de la livraison.
     */
    private static final String OPERATIONS_SQL = """
            WITH ops AS (
                SELECT 'PAYMENT' AS source, p.id AS source_id,
                       COALESCE(a.traveler_id, nt.traveler_id) AS traveler_id,
                       p.rail AS rail, p.currency AS currency,
                       CASE WHEN ps.id IS NOT NULL THEN ps.traveler_payout_amount
                            ELSE p.amount - p.commission_amount + COALESCE(vt.top_up, 0) END AS net,
                       CASE WHEN ps.id IS NOT NULL THEN p.commission_amount
                            ELSE p.commission_amount - COALESCE(vt.top_up, 0) END AS commission,
                       CASE WHEN ps.id IS NOT NULL
                            THEN COALESCE(ps.completed_at AT TIME ZONE 'UTC', p.escrow_released_at)
                            ELSE p.escrow_released_at END AS paid_at,
                       TRUE AS counts,
                       (ps.id IS NOT NULL AND ps.completed_at IS NULL) AS date_estimated,
                       FALSE AS delivery_fallback
                FROM payments p
                LEFT JOIN bids b ON b.id = p.bid_id
                LEFT JOIN announcements a ON a.id = b.announcement_id
                LEFT JOIN negotiation_threads nt ON nt.id = p.negotiation_thread_id
                LEFT JOIN payment_splits ps ON ps.payment_id = p.id AND ps.deleted_at IS NULL
                LEFT JOIN LATERAL (
                    SELECT ROUND(p.commission_amount * (1 - cv.factor), 2) AS top_up
                    FROM commission_vouchers cv
                    WHERE cv.user_id = COALESCE(a.traveler_id, nt.traveler_id)
                      AND cv.consumed_on_bid_id = COALESCE(p.bid_id, nt.materialized_bid_id,
                          (SELECT mb.id FROM bids mb WHERE mb.linked_negotiation_thread_id = p.negotiation_thread_id
                           ORDER BY mb.created_at LIMIT 1))
                    ORDER BY cv.consumed_at LIMIT 1) vt ON TRUE
                WHERE p.deleted_at IS NULL AND p.status = 'RELEASED' AND p.escrow_released_at IS NOT NULL
                  AND (ps.id IS NULL OR (ps.status = 'COMPLETED' AND ps.traveler_payout_amount > 0))
                UNION ALL
                SELECT 'CASH', b.id, a.traveler_id, 'CASH',
                       CASE WHEN nt.id IS NOT NULL AND b.negotiated_net_eur IS NOT NULL THEN nt.currency
                            ELSE b.currency END,
                       COALESCE(b.negotiated_net_eur,
                                ROUND(COALESCE(b.weight_kg * a.price_per_kg, 0)
                                      + COALESCE((SELECT SUM(i.unit_price_net_snapshot * i.quantity)
                                                  FROM bid_grid_items i WHERE i.bid_id = b.id), 0), 2)),
                       CASE WHEN b.commission_status = 'CHARGED'
                            THEN COALESCE(b.cash_commission_charged_amount, tc.commission,
                                          b.negotiated_gross_eur - b.negotiated_net_eur) END,
                       -- Commande en ligne payée en espèces à la livraison (shopping lot 4) : le scan DEPART est la
                       -- réception du carton, avant tout paiement ; l'argent change de main à la livraison.
                       CASE WHEN b.parcel_kind = 'SHOPPING'
                            THEN COALESCE(b.delivered_at AT TIME ZONE 'UTC', b.updated_at)
                            ELSE COALESCE(h.at, b.delivered_at AT TIME ZONE 'UTC', b.updated_at) END,
                       TRUE,
                       (b.parcel_kind = 'SHOPPING' OR h.at IS NULL) AND b.delivered_at IS NULL,
                       b.parcel_kind <> 'SHOPPING' AND h.at IS NULL AND b.delivered_at IS NOT NULL
                FROM bids b
                JOIN announcements a ON a.id = b.announcement_id
                LEFT JOIN negotiation_threads nt ON nt.id = b.linked_negotiation_thread_id
                LEFT JOIN LATERAL (
                    SELECT MIN(COALESCE(te.offline_timestamp, te.scanned_at)) AS at
                    FROM tracking_events te
                    WHERE te.bid_id = b.id AND te.event_type = 'DEPART') h ON TRUE
                LEFT JOIN LATERAL (
                    SELECT CAST(al.payload ->> 'commission' AS NUMERIC) AS commission
                    FROM audit_log al
                    WHERE al.entity_type = 'NEGOTIATION_THREAD' AND al.entity_id = b.linked_negotiation_thread_id
                      AND al.action = 'CASH_COMMISSION_CHARGED'
                    ORDER BY al.created_at DESC, al.id DESC LIMIT 1) tc ON TRUE
                WHERE b.payment_method = 'CASH' AND b.status = 'COMPLETED'
                UNION ALL
                SELECT 'SUPPLEMENT', s.id, s.traveler_id, s.rail, s.currency, s.net_amount, s.commission_amount,
                       CASE WHEN s.rail = 'CASH' THEN COALESCE(b.delivered_at AT TIME ZONE 'UTC', b.updated_at)
                            ELSE s.paid_out_at AT TIME ZONE 'UTC' END,
                       FALSE,
                       s.rail = 'CASH' AND b.delivered_at IS NULL,
                       FALSE
                FROM bid_supplements s
                JOIN bids b ON b.id = s.bid_id
                WHERE s.deleted_at IS NULL
                  AND ((s.rail <> 'CASH' AND s.paid_out_at IS NOT NULL)
                       OR (s.rail = 'CASH' AND s.status = 'PAID' AND b.status = 'COMPLETED'))
                UNION ALL
                SELECT 'AMENDMENT', m.id, m.traveler_id, m.rail, m.currency, m.net_amount, m.commission_amount,
                       CASE WHEN m.rail = 'CASH' THEN COALESCE(b.delivered_at AT TIME ZONE 'UTC', b.updated_at)
                            ELSE m.paid_out_at AT TIME ZONE 'UTC' END,
                       FALSE,
                       m.rail = 'CASH' AND b.delivered_at IS NULL,
                       FALSE
                FROM bid_amendments m
                JOIN bids b ON b.id = m.bid_id
                WHERE m.deleted_at IS NULL
                  AND ((m.rail <> 'CASH' AND m.paid_out_at IS NOT NULL)
                       OR (m.rail = 'CASH' AND m.status IN ('ACCEPTED', 'PAYOUT_PENDING', 'PAID_OUT')
                           AND b.status = 'COMPLETED'))
            )
            SELECT * FROM ops
            WHERE paid_at >= :from AND paid_at < :to
            ORDER BY paid_at, source_id
            """;

    /**
     * Remboursements, un par événement. Paiement RELEASED hors partage admin (le partage intègre la part de
     * l'expéditeur) : les audits {@code PAYMENT_PARTIALLY_REFUNDED} (en séquestre) et {@code REFUND_AFTER_RELEASE}
     * (après versement, webhook {@code charge.refunded}) portent le montant remboursé CUMULÉ ({@code refundedAmount}) :
     * la différence avec l'audit précédent donne chaque remboursement, à sa date. Ce que l'audit n'explique pas
     * ({@code refunded_amount} au-delà du dernier cumul audité) sort en une ligne datée de la dernière mise à jour du
     * paiement, estimée, et comptée après versement par prudence. Supplément et modification en ligne : REFUNDED alors
     * que {@code paid_out_at} est posé, après versement. Seuls les paiements versés (RELEASED) sont lus : un paiement
     * remboursé jamais versé n'est pas une opération. Fenêtre sur la date du REMBOURSEMENT seulement : chaque
     * remboursement sort une seule fois, dans le rapport de son année.
     */
    private static final String REFUNDS_SQL = """
            WITH pay AS (
                SELECT p.id, COALESCE(a.traveler_id, nt.traveler_id) AS traveler_id, p.currency, p.refunded_amount,
                       p.escrow_released_at, p.updated_at,
                       (SELECT MIN(tr.created_at) FROM audit_log tr
                        WHERE p.stripe_transfer_id IS NOT NULL
                          AND tr.entity_type = 'TRANSFER' AND tr.action = 'TRANSFER_REVERSED'
                          AND tr.payload ->> 'transferId' = p.stripe_transfer_id) AS reimbursed_at,
                       p.amount AS payment_amount, p.amount - p.commission_amount AS payment_net
                FROM payments p
                LEFT JOIN bids b ON b.id = p.bid_id
                LEFT JOIN announcements a ON a.id = b.announcement_id
                LEFT JOIN negotiation_threads nt ON nt.id = p.negotiation_thread_id
                WHERE p.deleted_at IS NULL AND p.status = 'RELEASED' AND p.escrow_released_at IS NOT NULL
                  AND p.refunded_amount > 0
                  AND NOT EXISTS (SELECT 1 FROM payment_splits ps
                                  WHERE ps.payment_id = p.id AND ps.deleted_at IS NULL)
            ),
            events AS (
                SELECT pay.id AS payment_id, al.id AS audit_id, al.created_at AS at, al.action,
                       CAST(al.payload ->> 'refundedAmount' AS NUMERIC) AS cumulative
                FROM pay
                JOIN audit_log al ON al.entity_type = 'PAYMENT' AND al.entity_id = pay.id
                 AND al.action IN ('PAYMENT_PARTIALLY_REFUNDED', 'REFUND_AFTER_RELEASE')
                WHERE al.payload ->> 'refundedAmount' IS NOT NULL
            ),
            steps AS (
                SELECT payment_id, at, action, cumulative,
                       cumulative - COALESCE(LAG(cumulative) OVER (PARTITION BY payment_id ORDER BY at, audit_id), 0)
                           AS amount
                FROM events
            ),
            refunds AS (
                SELECT 'PAYMENT' AS source, pay.id AS source_id, pay.traveler_id, pay.currency, s.amount,
                       pay.escrow_released_at AS operation_paid_at, s.at AS refunded_at,
                       FALSE AS estimated,
                       (s.action = 'REFUND_AFTER_RELEASE' OR s.at > pay.escrow_released_at) AS after_release,
                       pay.reimbursed_at AS reimbursed_at, pay.payment_amount AS payment_amount,
                       pay.payment_net AS payment_net
                FROM steps s JOIN pay ON pay.id = s.payment_id
                WHERE s.amount > 0
                UNION ALL
                SELECT 'PAYMENT', pay.id, pay.traveler_id, pay.currency,
                       pay.refunded_amount - COALESCE((SELECT MAX(e.cumulative) FROM events e
                                                       WHERE e.payment_id = pay.id), 0),
                       pay.escrow_released_at, pay.updated_at, TRUE, TRUE, pay.reimbursed_at, pay.payment_amount,
                       pay.payment_net
                FROM pay
                WHERE pay.refunded_amount > COALESCE((SELECT MAX(e.cumulative) FROM events e
                                                      WHERE e.payment_id = pay.id), 0)
                UNION ALL
                SELECT 'SUPPLEMENT', s.id, s.traveler_id, s.currency, s.net_amount,
                       s.paid_out_at AT TIME ZONE 'UTC', s.refunded_at AT TIME ZONE 'UTC', FALSE, TRUE,
                       CAST(NULL AS TIMESTAMPTZ), CAST(NULL AS NUMERIC), CAST(NULL AS NUMERIC)
                FROM bid_supplements s
                WHERE s.deleted_at IS NULL AND s.rail <> 'CASH' AND s.status = 'REFUNDED'
                  AND s.paid_out_at IS NOT NULL AND s.refunded_at IS NOT NULL
                UNION ALL
                SELECT 'AMENDMENT', m.id, m.traveler_id, m.currency, m.net_amount,
                       m.paid_out_at AT TIME ZONE 'UTC', m.refunded_at AT TIME ZONE 'UTC', FALSE, TRUE,
                       CAST(NULL AS TIMESTAMPTZ), CAST(NULL AS NUMERIC), CAST(NULL AS NUMERIC)
                FROM bid_amendments m
                WHERE m.deleted_at IS NULL AND m.rail <> 'CASH' AND m.status = 'REFUNDED'
                  AND m.paid_out_at IS NOT NULL AND m.refunded_at IS NOT NULL
            )
            SELECT * FROM refunds
            WHERE refunded_at >= :from AND refunded_at < :to
            ORDER BY refunded_at, source_id
            """;

    /**
     * Colis en espèces dont la remise (scan DEPART) tombe dans la fenêtre mais qui ne sont pas encore livrés : ils
     * ne sont comptés qu'une fois COMPLETED, à la date de leur remise. Un colis remis en décembre et livré en janvier
     * manque donc au fichier de l'année de la remise s'il est généré avant la livraison. Jamais une commande en ligne
     * payée en espèces à la livraison : datée de sa livraison, elle n'appartient pas encore à la fenêtre de sa remise.
     */
    private static final String CASH_IN_FLIGHT_SQL = """
            SELECT b.id, a.traveler_id, b.currency, h.at AS handed_over_at
            FROM bids b
            JOIN announcements a ON a.id = b.announcement_id
            JOIN LATERAL (
                SELECT MIN(COALESCE(te.offline_timestamp, te.scanned_at)) AS at
                FROM tracking_events te
                WHERE te.bid_id = b.id AND te.event_type = 'DEPART') h ON h.at IS NOT NULL
            WHERE b.payment_method = 'CASH' AND b.status IN ('HANDED_OVER', 'IN_TRANSIT', 'ARRIVED')
              AND b.parcel_kind <> 'SHOPPING'
              AND h.at >= :from AND h.at < :to
            ORDER BY h.at, b.id
            """;

    /** Partages admin décidés, part du voyageur non nulle, transfert pas encore terminé (état courant, sans fenêtre). */
    private static final String PENDING_SPLITS_SQL = """
            SELECT p.id AS payment_id, COALESCE(a.traveler_id, nt.traveler_id, ps.traveler_id) AS traveler_id,
                   p.currency, ps.traveler_payout_amount, p.commission_amount, ps.status,
                   ps.created_at AT TIME ZONE 'UTC' AS decided_at
            FROM payment_splits ps
            JOIN payments p ON p.id = ps.payment_id
            LEFT JOIN bids b ON b.id = p.bid_id
            LEFT JOIN announcements a ON a.id = b.announcement_id
            LEFT JOIN negotiation_threads nt ON nt.id = p.negotiation_thread_id
            WHERE ps.deleted_at IS NULL AND ps.status <> 'COMPLETED' AND ps.traveler_payout_amount > 0
              AND p.deleted_at IS NULL AND p.status = 'RELEASED'
            ORDER BY ps.created_at, p.id
            """;

    /**
     * Pays, statut et présence des données d'identité, jamais leur valeur ni le NIF. Identité complète : compte non
     * supprimé et, pour un professionnel, raison sociale et immatriculation ; sinon prénom, nom, date de naissance et
     * adresse. Comptes supprimés compris (ils sortent incomplets, avec leur résidence figée à la suppression).
     */
    private static final String TRAVELERS_SQL = """
            SELECT u.id, COALESCE(u.country, u.tax_declared_residence_country) AS country, u.traveler_status,
                   u.business_country, u.tax_residence_country,
                   u.tax_identification_number IS NOT NULL AS tax_provided,
                   (u.deleted_at IS NULL AND CASE
                        WHEN u.traveler_status = 'PROFESSIONAL'
                            THEN u.business_name IS NOT NULL AND u.business_registration_number IS NOT NULL
                        ELSE u.first_name IS NOT NULL AND u.last_name IS NOT NULL AND u.birth_date IS NOT NULL
                             AND u.residence_street IS NOT NULL END) AS identity_complete
            FROM users u
            WHERE u.id IN (:ids)
            """;

    /**
     * Le voyageur a-t-il reçu de l'argent depuis {@code :since} (tous rails) ? Mêmes prédicats que
     * {@link #OPERATIONS_SQL}, un {@code EXISTS} par chemin, chacun partant d'une colonne indexée
     * ({@code announcements.traveler_id}, {@code negotiation_threads.traveler_id}, {@code traveler_id} des suppléments
     * et modifications, indexés par V376). SQL portable : aussi exécuté sur H2 par les tests du contexte Spring.
     */
    private static final String HAS_BEEN_PAID_SQL = """
            SELECT CASE WHEN
                EXISTS (SELECT 1 FROM announcements a
                        JOIN bids b ON b.announcement_id = a.id
                        JOIN payments p ON p.bid_id = b.id
                        WHERE a.traveler_id = :id AND p.deleted_at IS NULL AND p.status = 'RELEASED'
                          AND p.escrow_released_at >= :since
                          AND NOT EXISTS (SELECT 1 FROM payment_splits ps WHERE ps.payment_id = p.id
                                          AND ps.deleted_at IS NULL AND ps.traveler_payout_amount = 0))
                OR EXISTS (SELECT 1 FROM negotiation_threads nt
                           JOIN payments p ON p.negotiation_thread_id = nt.id
                           WHERE nt.traveler_id = :id AND p.deleted_at IS NULL AND p.status = 'RELEASED'
                             AND p.escrow_released_at >= :since
                             AND NOT EXISTS (SELECT 1 FROM payment_splits ps WHERE ps.payment_id = p.id
                                             AND ps.deleted_at IS NULL AND ps.traveler_payout_amount = 0))
                OR EXISTS (SELECT 1 FROM announcements a
                           JOIN bids b ON b.announcement_id = a.id
                           WHERE a.traveler_id = :id AND b.payment_method = 'CASH' AND b.status = 'COMPLETED'
                             AND (b.delivered_at >= :sinceUtc OR (b.delivered_at IS NULL AND b.updated_at >= :since)))
                OR EXISTS (SELECT 1 FROM bid_supplements s
                           WHERE s.traveler_id = :id AND s.deleted_at IS NULL AND s.paid_out_at >= :sinceUtc)
                OR EXISTS (SELECT 1 FROM bid_amendments m
                           WHERE m.traveler_id = :id AND m.deleted_at IS NULL AND m.paid_out_at >= :sinceUtc)
            THEN TRUE ELSE FALSE END
            """;

    /**
     * Version groupée de {@link #HAS_BEEN_PAID_SQL} (toutes dates) pour le planificateur des rappels : mêmes chemins et
     * mêmes prédicats, une requête par paquet de voyageurs au lieu d'une par voyageur.
     */
    private static final String PAID_TRAVELERS_SQL = """
            SELECT a.traveler_id AS id FROM announcements a
            JOIN bids b ON b.announcement_id = a.id
            JOIN payments p ON p.bid_id = b.id
            WHERE a.traveler_id IN (:ids) AND p.deleted_at IS NULL AND p.status = 'RELEASED'
              AND p.escrow_released_at IS NOT NULL
              AND NOT EXISTS (SELECT 1 FROM payment_splits ps WHERE ps.payment_id = p.id
                              AND ps.deleted_at IS NULL AND ps.traveler_payout_amount = 0)
            UNION
            SELECT nt.traveler_id FROM negotiation_threads nt
            JOIN payments p ON p.negotiation_thread_id = nt.id
            WHERE nt.traveler_id IN (:ids) AND p.deleted_at IS NULL AND p.status = 'RELEASED'
              AND p.escrow_released_at IS NOT NULL
              AND NOT EXISTS (SELECT 1 FROM payment_splits ps WHERE ps.payment_id = p.id
                              AND ps.deleted_at IS NULL AND ps.traveler_payout_amount = 0)
            UNION
            SELECT a.traveler_id FROM announcements a
            JOIN bids b ON b.announcement_id = a.id
            WHERE a.traveler_id IN (:ids) AND b.payment_method = 'CASH' AND b.status = 'COMPLETED'
            UNION
            SELECT s.traveler_id FROM bid_supplements s
            WHERE s.traveler_id IN (:ids) AND s.deleted_at IS NULL AND s.paid_out_at IS NOT NULL
            UNION
            SELECT m.traveler_id FROM bid_amendments m
            WHERE m.traveler_id IN (:ids) AND m.deleted_at IS NULL AND m.paid_out_at IS NOT NULL
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public Dac7ReportReadModel(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Lignes versées dans {@code [from, to[}. */
    public List<OperationRow> operations(Instant from, Instant to) {
        return jdbc.query(OPERATIONS_SQL, window(from, to), (rs, i) -> new OperationRow(
                Dac7Source.valueOf(rs.getString("source")),
                uuid(rs, "source_id"),
                uuid(rs, "traveler_id"),
                rs.getString("rail"),
                rs.getString("currency"),
                rs.getBigDecimal("net"),
                rs.getBigDecimal("commission"),
                instant(rs, "paid_at"),
                rs.getBoolean("counts"),
                rs.getBoolean("date_estimated"),
                rs.getBoolean("delivery_fallback")));
    }

    /** Remboursements datés dans {@code [from, to[}. */
    public List<RefundRow> refunds(Instant from, Instant to) {
        return jdbc.query(REFUNDS_SQL, window(from, to), (rs, i) -> new RefundRow(
                Dac7Source.valueOf(rs.getString("source")),
                uuid(rs, "source_id"),
                uuid(rs, "traveler_id"),
                rs.getString("currency"),
                rs.getBigDecimal("amount"),
                instant(rs, "operation_paid_at"),
                instant(rs, "refunded_at"),
                rs.getBoolean("estimated"),
                rs.getBoolean("after_release"),
                instant(rs, "reimbursed_at"),
                rs.getBigDecimal("payment_amount"),
                rs.getBigDecimal("payment_net")));
    }

    /** Colis espèces remis dans {@code [from, to[} et pas encore livrés. */
    public List<CashInFlightRow> cashInFlight(Instant from, Instant to) {
        return jdbc.query(CASH_IN_FLIGHT_SQL, window(from, to), (rs, i) -> new CashInFlightRow(
                uuid(rs, "id"),
                uuid(rs, "traveler_id"),
                rs.getString("currency"),
                instant(rs, "handed_over_at")));
    }

    public List<PendingSplitRow> pendingSplits() {
        return jdbc.query(PENDING_SPLITS_SQL, new MapSqlParameterSource(), (rs, i) -> new PendingSplitRow(
                uuid(rs, "payment_id"),
                uuid(rs, "traveler_id"),
                rs.getString("currency"),
                rs.getBigDecimal("traveler_payout_amount"),
                rs.getBigDecimal("commission_amount"),
                rs.getString("status"),
                instant(rs, "decided_at")));
    }

    /** Par paquets de {@link #IN_CHUNK} identifiants. */
    public List<TravelerRow> travelers(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<UUID> all = new ArrayList<>(ids);
        List<TravelerRow> rows = new ArrayList<>();
        for (int start = 0; start < all.size(); start += IN_CHUNK) {
            List<UUID> chunk = all.subList(start, Math.min(all.size(), start + IN_CHUNK));
            rows.addAll(jdbc.query(TRAVELERS_SQL, new MapSqlParameterSource("ids", chunk), (rs, i) -> new TravelerRow(
                    uuid(rs, "id"),
                    rs.getString("country"),
                    rs.getString("traveler_status"),
                    rs.getString("business_country"),
                    rs.getString("tax_residence_country"),
                    rs.getBoolean("tax_provided"),
                    rs.getBoolean("identity_complete"))));
        }
        return rows;
    }

    /** Parmi {@code ids}, les voyageurs déjà payés au moins une fois (tous rails, toutes dates), par paquets. */
    public java.util.Set<UUID> paidTravelers(Collection<UUID> ids) {
        java.util.Set<UUID> paid = new java.util.HashSet<>();
        if (ids == null || ids.isEmpty()) {
            return paid;
        }
        List<UUID> all = new ArrayList<>(ids);
        for (int start = 0; start < all.size(); start += IN_CHUNK) {
            List<UUID> chunk = all.subList(start, Math.min(all.size(), start + IN_CHUNK));
            jdbc.query(PAID_TRAVELERS_SQL, new MapSqlParameterSource("ids", chunk), rs -> {
                UUID id = uuid(rs, "id");
                if (id != null) {
                    paid.add(id);
                }
            });
        }
        return paid;
    }

    /** Le voyageur a-t-il déjà reçu de l'argent, toutes dates confondues ? */
    public boolean hasBeenPaid(UUID travelerId) {
        return hasBeenPaidSince(travelerId, Instant.EPOCH);
    }

    /** Le voyageur a-t-il reçu de l'argent depuis {@code since} ? */
    public boolean hasBeenPaidSince(UUID travelerId, Instant since) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", travelerId)
                .addValue("since", OffsetDateTime.ofInstant(since, ZoneOffset.UTC))
                .addValue("sinceUtc", LocalDateTime.ofInstant(since, ZoneOffset.UTC));
        return Boolean.TRUE.equals(jdbc.queryForObject(HAS_BEEN_PAID_SQL, params, Boolean.class));
    }

    private static MapSqlParameterSource window(Instant from, Instant to) {
        return new MapSqlParameterSource()
                .addValue("from", OffsetDateTime.ofInstant(from, ZoneOffset.UTC))
                .addValue("to", OffsetDateTime.ofInstant(to, ZoneOffset.UTC));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static UUID uuid(ResultSet rs, String column) throws SQLException {
        Object value = rs.getObject(column);
        if (value == null) {
            return null;
        }
        return value instanceof UUID u ? u : UUID.fromString(value.toString());
    }
}
