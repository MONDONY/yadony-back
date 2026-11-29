package com.yadony.api.matching;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

/**
 * Lectures légères du classement des annonces (fragment de {@link AnnouncementRepository}).
 * Une projection par Criteria applique la même {@link Specification} que {@code findAll} :
 * mêmes filtres, même ordre, même découpe, sans entité ni collection chargée.
 */
public interface AnnouncementRankingQueries {

    /**
     * Pendant léger de {@code findAll(spec, pageable)} : mêmes lignes, dans le même ordre
     * (tri du {@code pageable}, ou celui posé par la spécification quand il est non trié),
     * limitées à la page demandée. Aucun COUNT.
     */
    List<RankingRow> findRankingRows(Specification<AnnouncementEntity> spec, Pageable pageable);

    /**
     * Nombre de groupes de la spécification : tous les trajets d'un même voyageur sur un même corridor
     * (villes de départ et d'arrivée) et un même mode de transport comptent pour un, une annonce
     * isolée aussi. C'est le total d'une recherche qui présente une carte par groupe.
     */
    long countSeriesGroups(Specification<AnnouncementEntity> spec);

    /** Types de contenu acceptés des annonces données, en une requête (absentes = aucune entrée). */
    Map<UUID, List<String>> findAcceptedContentTypes(Collection<UUID> announcementIds);
}
