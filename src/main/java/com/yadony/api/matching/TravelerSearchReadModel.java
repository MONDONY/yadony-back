package com.yadony.api.matching;

import com.yadony.api.common.PersonNameSearch;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Lecture SQL de la recherche de voyageurs par leur nom ({@link TravelerSearchService}) : les voyageurs classés, au
 * plus {@code limit}. Leurs trajets ouverts sont relus ensuite par
 * {@link AnnouncementSpecification#openInSearch}, qui fait foi.
 *
 * <p>Pas d'index dédié : la jointure part des trajets ouverts (index sur {@code status} et {@code traveler_id}),
 * seuls les voyageurs qui en ont passent le filtre sur les noms.
 */
@Repository
public class TravelerSearchReadModel {

    /**
     * Pendant SQL EXACT de {@link AnnouncementSpecification#openInSearch} (statut {@code ACTIVE}, visible du public,
     * date limite de remise non passée, départ aujourd'hui ou plus tard) : les deux évoluent ensemble, un test
     * compare leurs résultats ({@code TravelerSearchControllerIT}).
     */
    static final String OPEN_TRIP = """
            a.deleted_at IS NULL
              AND a.status = 'ACTIVE'
              AND a.hidden = FALSE
              AND (a.linked_package_request_id IS NULL
                   OR (a.surplus_published = TRUE AND a.available_kg > 0))
              AND (a.handover_deadline IS NULL OR a.handover_deadline > :now)
              AND a.departure_date >= :today
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public TravelerSearchReadModel(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Voyageur retenu et son nombre de trajets ouverts. */
    record Candidate(UUID travelerId, int openTripCount) {
    }

    /**
     * Voyageurs qui ont au moins un trajet ouvert et dont le nom correspond à la saisie ({@link PersonNameSearch}).
     *
     * <p>Ordre : un nom qui commence par la saisie avant un mot au milieu d'un nom, puis le plus de trajets ouverts,
     * puis le plus d'avis. Seuls les comptes actifs (ni supprimés, ni suspendus, ni bannis, ni en cours de
     * suppression) ; jamais {@code viewerId} ni {@code excludedIds}.
     *
     * @param normalizedQuery saisie passée par {@link PersonNameSearch#normalize}, assez longue
     */
    List<Candidate> findTravelers(String normalizedQuery, UUID viewerId, Collection<UUID> excludedIds,
                                  LocalDate today, LocalDateTime nowUtc, int limit) {
        MapSqlParameterSource params = PersonNameSearch.params(normalizedQuery)
                .addValue("today", today)
                .addValue("now", nowUtc)
                .addValue("limit", limit);
        String sql = """
                SELECT x.id, x.open_count FROM (
                    SELECT u.id, t.cnt AS open_count, u.rating_count, %s
                    FROM users u
                    JOIN (
                        SELECT a.traveler_id, COUNT(*) AS cnt
                        FROM announcements a
                        WHERE %s
                        GROUP BY a.traveler_id
                    ) t ON t.traveler_id = u.id
                    WHERE u.deleted_at IS NULL
                      AND u.status = 'ACTIVE'%s
                ) x
                WHERE %s
                ORDER BY %s, x.open_count DESC, x.rating_count DESC, x.id
                LIMIT :limit
                """.formatted(PersonNameSearch.nameColumns(), OPEN_TRIP, PersonNameSearch.exclusions(params, viewerId, excludedIds),
                PersonNameSearch.matches(), PersonNameSearch.prefixRank());
        return jdbc.query(sql, params, (rs, i) -> new Candidate(rs.getObject("id", UUID.class), rs.getInt("open_count")));
    }
}
