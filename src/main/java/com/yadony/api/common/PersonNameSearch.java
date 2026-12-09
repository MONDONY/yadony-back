package com.yadony.api.common;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/**
 * Recherche d'une personne par son nom, partagée par la recherche de voyageurs ({@code matching/}) et celle des
 * auteurs de demandes d'envoi ({@code requests/}) : nettoyage de la saisie et fragments SQL de correspondance.
 *
 * <p>Règles communes :
 * <ul>
 *   <li>saisie nettoyée (espaces, {@code @} initial de l'identifiant), repliée (minuscules, sans accent, tiret et
 *       apostrophe vus comme des espaces) ; moins de {@value #MIN_QUERY_LENGTH} caractères : l'appelant renvoie une
 *       liste vide sans lire la base ;</li>
 *   <li>correspondance par préfixe de mot sur le prénom, le nom et le nom commercial (raison sociale d'un
 *       professionnel, société d'un compte PRO), par préfixe sur l'identifiant ;</li>
 *   <li>classement : un nom qui commence par la saisie avant un mot au milieu d'un nom.</li>
 * </ul>
 *
 * <p>Repli SQL par {@code translate()} avec la table de {@link AccentFolding} (l'extension {@code unaccent} n'est
 * pas disponible), appliquée aux colonnes et à la saisie.
 *
 * <p>Usage : la requête sélectionne {@link #nameColumns()} depuis {@code users u} dans une sous-requête aliasée
 * {@code x}, filtre par {@link #matches()} et trie d'abord par {@link #prefixRank()} ; les paramètres viennent de
 * {@link #params(String)}.
 */
public final class PersonNameSearch {

    public static final int MIN_QUERY_LENGTH = 2;
    public static final int MAX_QUERY_LENGTH = 64;
    /** Nombre maximal de personnes renvoyées par une recherche. */
    public static final int MAX_RESULTS = 8;

    /** Séparateurs de mots repliés en espace, en plus des accents : « Marie-Claire », « N'Diaye ». */
    static final String SEPARATORS = "-'’";

    static final String FOLD_FROM = AccentFolding.ACCENTED + SEPARATORS;
    static final String FOLD_TO = AccentFolding.UNACCENTED + " ".repeat(SEPARATORS.length());

    private static final String FOLD = "translate(lower(trim(%s)), :foldFrom, :foldTo)";

    private PersonNameSearch() {}

    /**
     * Saisie comparable aux noms repliés en base : espaces retirés et réduits, {@code @} initial retiré (« @koro »
     * cherche l'identifiant « koro »), minuscules sans accent, longueur bornée. Jamais {@code null}.
     */
    public static String normalize(String rawQuery) {
        if (rawQuery == null) {
            return "";
        }
        String q = rawQuery.strip();
        while (q.startsWith("@")) {
            q = q.substring(1).strip();
        }
        q = fold(q);
        return q.length() > MAX_QUERY_LENGTH ? q.substring(0, MAX_QUERY_LENGTH).strip() : q;
    }

    /** {@code true} si la saisie normalisée est trop courte pour lancer une recherche. */
    public static boolean tooShort(String normalizedQuery) {
        return normalizedQuery.length() < MIN_QUERY_LENGTH;
    }

    /** Paramètres liés aux fragments : motifs {@code LIKE} de la saisie normalisée et table de repli. */
    public static MapSqlParameterSource params(String normalizedQuery) {
        String escaped = escapeLike(normalizedQuery);
        return new MapSqlParameterSource()
                .addValue("prefix", escaped + "%")
                .addValue("word", "% " + escaped + "%")
                .addValue("foldFrom", FOLD_FROM)
                .addValue("foldTo", FOLD_TO);
    }

    /**
     * Colonnes repliées de {@code users u} : {@code fn} (prénom), {@code ln} (nom), {@code un} (identifiant),
     * {@code bn} (raison sociale, seulement pour un professionnel, seule visible des autres) et {@code pn} (société
     * d'un compte PRO). À placer dans la liste de sélection de la sous-requête {@code x}.
     */
    public static String nameColumns() {
        return col("u.first_name") + " AS fn, "
                + col("u.last_name") + " AS ln, "
                + col("u.username") + " AS un, "
                + "CASE WHEN u.traveler_status = 'PROFESSIONAL' THEN " + col("u.business_name") + " END AS bn, "
                + "CASE WHEN u.is_pro_account = TRUE THEN " + col("u.pro_company_name") + " END AS pn";
    }

    /** Condition sur la sous-requête {@code x} : un nom commence par la saisie, ou un mot d'un nom. */
    public static String matches() {
        return "(" + startsWith() + " OR " + wordStartsWith() + ")";
    }

    /** Clé de tri : 0 si un nom commence par la saisie, 1 si seul un mot au milieu d'un nom correspond. */
    public static String prefixRank() {
        return "CASE WHEN " + startsWith() + " THEN 0 ELSE 1 END";
    }

    /**
     * Exclusions de {@code users u} : l'appelant et les comptes masqués (blocages, voir {@link BlockVisibility}).
     * Ajoute les paramètres nécessaires ; chaîne vide quand il n'y a rien à exclure.
     */
    public static String exclusions(MapSqlParameterSource params, java.util.UUID viewerId,
                                    java.util.Collection<java.util.UUID> excludedIds) {
        StringBuilder sql = new StringBuilder();
        if (viewerId != null) {
            sql.append(" AND u.id <> :viewerId");
            params.addValue("viewerId", viewerId);
        }
        if (excludedIds != null && !excludedIds.isEmpty()) {
            sql.append(" AND u.id NOT IN (:excludedIds)");
            params.addValue("excludedIds", excludedIds);
        }
        return sql.toString();
    }

    /**
     * Repli de la saisie, identique au {@code translate()} SQL : minuscules, sans accent, séparateurs de mots en
     * espace, espaces répétés réduits à un seul.
     */
    static String fold(String raw) {
        String lower = AccentFolding.fold(raw);
        StringBuilder out = new StringBuilder(lower.length());
        for (char c : lower.toCharArray()) {
            out.append(SEPARATORS.indexOf(c) >= 0 ? ' ' : c);
        }
        return out.toString().trim().replaceAll("\\s+", " ");
    }

    /** {@code %}, {@code _} et la barre oblique inverse de la saisie restent des caractères, pas des jokers. */
    static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String col(String column) {
        return FOLD.formatted(column);
    }

    /** Un nom (prénom, nom, prénom et nom, identifiant, raison sociale) commence par la saisie. */
    private static String startsWith() {
        return "(x.fn LIKE :prefix ESCAPE '\\' OR x.ln LIKE :prefix ESCAPE '\\'"
                + " OR (x.fn || ' ' || x.ln) LIKE :prefix ESCAPE '\\'"
                + " OR x.un LIKE :prefix ESCAPE '\\'"
                + " OR x.bn LIKE :prefix ESCAPE '\\' OR x.pn LIKE :prefix ESCAPE '\\')";
    }

    /** Un mot d'un nom, après le premier, commence par la saisie (« Sow » dans « Amadou Sow Transports »). */
    private static String wordStartsWith() {
        return "(x.fn LIKE :word ESCAPE '\\' OR x.ln LIKE :word ESCAPE '\\'"
                + " OR x.bn LIKE :word ESCAPE '\\' OR x.pn LIKE :word ESCAPE '\\')";
    }
}
