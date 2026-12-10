package com.yadony.api.requests.repository;

import com.yadony.api.common.PersonNameSearch;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Lecture SQL de la recherche d'auteurs de demandes d'envoi par leur nom : les auteurs classés, au plus
 * {@code limit}. Leurs demandes ouvertes sont relues ensuite par
 * {@code PackageRequestSpecifications.openOnly()}, qui fait foi.
 *
 * <p>Pas d'index dédié : la jointure part des demandes ouvertes, seuls leurs auteurs passent le filtre sur les noms.
 */
@Repository
public class PackageRequestAuthorSearchReadModel {

    /**
     * Pendant SQL EXACT de la recherche de colis ({@code PackageRequestSpecifications.openOnly()} sur l'entité, qui
     * écarte les lignes supprimées) : les deux évoluent ensemble, un test compare leurs résultats
     * ({@code PackageRequestAuthorSearchControllerIT}).
     */
    public static final String OPEN_REQUEST = """
            pr.deleted_at IS NULL
              AND pr.status IN ('OPEN', 'NEGOTIATING')
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public PackageRequestAuthorSearchReadModel(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Auteur retenu et son nombre de demandes ouvertes. */
    public record Candidate(UUID userId, int openRequestCount) {
    }

    /**
     * Auteurs qui ont au moins une demande ouverte et dont le nom correspond à la saisie ({@link PersonNameSearch}).
     *
     * <p>Ordre : un nom qui commence par la saisie avant un mot au milieu d'un nom, puis le plus de demandes
     * ouvertes, puis le plus d'avis. Seuls les comptes actifs ; jamais {@code viewerId} ni {@code excludedIds}.
     *
     * @param normalizedQuery saisie passée par {@link PersonNameSearch#normalize}, assez longue
     */
    public List<Candidate> findAuthors(String normalizedQuery, UUID viewerId, Collection<UUID> excludedIds, int limit) {
        MapSqlParameterSource params = PersonNameSearch.params(normalizedQuery).addValue("limit", limit);
        String sql = """
                SELECT x.id, x.open_count FROM (
                    SELECT u.id, t.cnt AS open_count, u.rating_count, %s
                    FROM users u
                    JOIN (
                        SELECT pr.sender_id, COUNT(*) AS cnt
                        FROM package_requests pr
                        WHERE %s
                        GROUP BY pr.sender_id
                    ) t ON t.sender_id = u.id
                    WHERE u.deleted_at IS NULL
                      AND u.status = 'ACTIVE'%s
                ) x
                WHERE %s
                ORDER BY %s, x.open_count DESC, x.rating_count DESC, x.id
                LIMIT :limit
                """.formatted(PersonNameSearch.nameColumns(), OPEN_REQUEST,
                PersonNameSearch.exclusions(params, viewerId, excludedIds),
                PersonNameSearch.matches(), PersonNameSearch.prefixRank());
        return jdbc.query(sql, params, (rs, i) -> new Candidate(rs.getObject("id", UUID.class), rs.getInt("open_count")));
    }
}
