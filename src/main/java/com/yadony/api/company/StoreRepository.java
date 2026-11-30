package com.yadony.api.company;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface StoreRepository extends JpaRepository<StoreEntity, UUID> {

    List<StoreEntity> findByCompanyIdAndStatusOrderByNameAsc(UUID companyId, StoreStatus status);

    long countByCompanyIdAndStatus(UUID companyId, StoreStatus status);

    Optional<StoreEntity> findByIdAndCompanyIdAndStatus(UUID id, UUID companyId, StoreStatus status);

    /**
     * Le magasin est-il le magasin de départ ou d'arrivée d'un trajet non terminé ? SQL natif sur les colonnes
     * {@code departure_store_id} et {@code arrival_store_id} de {@code announcements} (V410). « Terminé » :
     * {@code AnnouncementStatus.OUT_OF_MARKET} (COMPLETED, CANCELLED, REMOVED_BY_ADMIN) ; un brouillon compte.
     */
    @Query(value = """
            SELECT EXISTS (
                SELECT 1 FROM announcements a
                WHERE (a.departure_store_id = :storeId OR a.arrival_store_id = :storeId)
                  AND a.deleted_at IS NULL
                  AND a.status NOT IN ('COMPLETED', 'CANCELLED', 'REMOVED_BY_ADMIN'))
            """, nativeQuery = true)
    boolean isUsedByUnfinishedTrip(@Param("storeId") UUID storeId);

    /**
     * Colis d'un magasin pour « Colis du magasin » (spec §8), triés par date de départ puis numéro. Seulement les
     * trajets créés par la société du magasin ({@code companyId}).
     * <ul>
     *   <li>{@code TO_RECEIVE} : colis ACCEPTED des trajets dont c'est le magasin de départ ; colis HANDED_OVER ou
     *       IN_TRANSIT des trajets dont c'est le magasin d'arrivée et sans {@code STORE_ARRIVAL}.</li>
     *   <li>{@code TO_DELIVER} : colis ARRIVED des trajets dont c'est le magasin d'arrivée.</li>
     * </ul>
     * Recherche ({@code q} non vide) : numéro contenant {@code numberPattern} (majuscules), ou prénom de l'expéditeur
     * commençant par {@code namePrefix}, ou, sur les seules lignes du côté arrivée, prénom du destinataire (début du
     * nom saisi) commençant par {@code namePrefix} ; prénoms comparés sans casse ni accent : {@code translate()} AVANT
     * {@code lower()}, avec la table de {@link com.yadony.api.common.AccentFolding} en minuscules ET en majuscules
     * (sous une base en locale C, {@code lower('É')} garde la majuscule accentuée). Le destinataire n'est jamais
     * cherchable côté départ : on n'y voit pas son nom.
     */
    @Query(value = """
            SELECT b.id FROM bids b
            JOIN announcements a ON a.id = b.announcement_id
            LEFT JOIN users u ON u.id = b.sender_id
            WHERE b.deleted_at IS NULL AND a.deleted_at IS NULL AND a.traveler_id = :companyId
              AND ((:tab = 'TO_RECEIVE'
                    AND ((a.departure_store_id = :storeId AND b.status = 'ACCEPTED')
                         OR (a.arrival_store_id = :storeId AND b.status IN ('HANDED_OVER', 'IN_TRANSIT')
                             AND NOT EXISTS (SELECT 1 FROM tracking_events e
                                             WHERE e.bid_id = b.id AND e.event_type = 'STORE_ARRIVAL'))))
                   OR (:tab = 'TO_DELIVER' AND a.arrival_store_id = :storeId AND b.status = 'ARRIVED'))
              AND (:q = ''
                   OR UPPER(b.tracking_number) LIKE :numberPattern
                   OR lower(translate(u.first_name, :accented, :unaccented)) LIKE :namePrefix
                   OR (a.arrival_store_id = :storeId AND b.status IN ('HANDED_OVER', 'IN_TRANSIT', 'ARRIVED')
                       AND lower(translate(trim(b.recipient_name), :accented, :unaccented)) LIKE :namePrefix))
            ORDER BY a.departure_date ASC, b.tracking_number ASC
            """,
            countQuery = """
            SELECT COUNT(*) FROM bids b
            JOIN announcements a ON a.id = b.announcement_id
            LEFT JOIN users u ON u.id = b.sender_id
            WHERE b.deleted_at IS NULL AND a.deleted_at IS NULL AND a.traveler_id = :companyId
              AND ((:tab = 'TO_RECEIVE'
                    AND ((a.departure_store_id = :storeId AND b.status = 'ACCEPTED')
                         OR (a.arrival_store_id = :storeId AND b.status IN ('HANDED_OVER', 'IN_TRANSIT')
                             AND NOT EXISTS (SELECT 1 FROM tracking_events e
                                             WHERE e.bid_id = b.id AND e.event_type = 'STORE_ARRIVAL'))))
                   OR (:tab = 'TO_DELIVER' AND a.arrival_store_id = :storeId AND b.status = 'ARRIVED'))
              AND (:q = ''
                   OR UPPER(b.tracking_number) LIKE :numberPattern
                   OR lower(translate(u.first_name, :accented, :unaccented)) LIKE :namePrefix
                   OR (a.arrival_store_id = :storeId AND b.status IN ('HANDED_OVER', 'IN_TRANSIT', 'ARRIVED')
                       AND lower(translate(trim(b.recipient_name), :accented, :unaccented)) LIKE :namePrefix))
            """,
            nativeQuery = true)
    Page<UUID> findStoreParcelIds(@Param("storeId") UUID storeId, @Param("companyId") UUID companyId,
                                  @Param("tab") String tab, @Param("q") String q,
                                  @Param("numberPattern") String numberPattern,
                                  @Param("namePrefix") String namePrefix,
                                  @Param("accented") String accented, @Param("unaccented") String unaccented,
                                  Pageable pageable);
}
