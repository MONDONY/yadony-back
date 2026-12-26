package com.yadony.api.supervision.history;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.common.supervision.ExchangeKind;
import com.yadony.api.common.supervision.ExchangeLog;
import com.yadony.api.common.supervision.ExchangeOrigin;
import com.yadony.api.common.supervision.ExchangeView;
import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCallLog;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Tables du schéma {@code supervision}. SQL direct et non JPA : ces tables ont leur propre suite de
 * migrations, et Hibernate refuserait de démarrer si elles manquaient.
 */
class HistoryStore {

    static final String SCHEMA = "supervision";
    private static final int QUERY_TIMEOUT_SECONDS = 10;
    private static final TypeReference<List<ExchangeView.Step>> STEPS = new TypeReference<>() { };

    /** Position dans la liste : deux échanges de la même microseconde se départagent par leur identifiant. */
    record Cursor(Instant at, long id) {
    }

    /** @param service null pour tous ; @param failed échecs et échanges incomplets seulement */
    record Filter(Instant from, Instant to, ObservedService service, boolean everything, boolean failed) {
    }

    record Usage(ObservedService service, int bucket, long calls, long failures, long totalMs) {
    }

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    HistoryStore(DataSource dataSource, ObjectMapper json) {
        this.dataSource = dataSource;
        this.json = json;
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    }

    /** Pas un bean {@code Flyway} : Spring Boot renoncerait alors à lancer la suite principale. */
    void migrate() {
        Flyway.configure().dataSource(dataSource).schemas(SCHEMA).locations("classpath:db/supervision").load().migrate();
    }

    void saveExchanges(UUID bootId, List<ExchangeLog.Unsaved> exchanges) {
        jdbc.batchUpdate("""
                INSERT INTO supervision.exchanges (boot_id, seq, at, request_id, kind, origin, method, route,
                    http_status, duration_ms, result, sql_count, steps, services, action)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?)
                ON CONFLICT (boot_id, seq) DO UPDATE SET
                    result = EXCLUDED.result, sql_count = EXCLUDED.sql_count, steps = EXCLUDED.steps,
                    services = EXCLUDED.services, action = EXCLUDED.action
                """, exchanges, exchanges.size(), (ps, unsaved) -> {
            ExchangeView e = unsaved.view();
            ps.setObject(1, bootId);
            ps.setLong(2, e.id());
            ps.setObject(3, utc(e.at()));
            ps.setString(4, e.requestId());
            ps.setString(5, e.kind() == null ? null : e.kind().name());
            ps.setString(6, e.origin().name());
            ps.setString(7, e.method());
            ps.setString(8, e.route().length() > 300 ? e.route().substring(0, 300) : e.route());
            ps.setInt(9, e.httpStatus());
            ps.setLong(10, e.durationMs());
            ps.setString(11, e.result().name());
            ps.setInt(12, e.sqlCount());
            ps.setString(13, write(e.steps()));
            ps.setArray(14, ps.getConnection().createArrayOf("text",
                    e.services().stream().map(Enum::name).toArray()));
            ps.setBoolean(15, unsaved.action());
        });
    }

    void addCounts(List<ServiceCallLog.MinuteCount> counts) {
        jdbc.batchUpdate("""
                INSERT INTO supervision.service_minutes AS m (service, minute, calls, failures, total_ms)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (service, minute) DO UPDATE SET calls = m.calls + EXCLUDED.calls,
                    failures = m.failures + EXCLUDED.failures, total_ms = m.total_ms + EXCLUDED.total_ms
                """, counts, Math.max(1, counts.size()), (ps, c) -> {
            ps.setString(1, c.service().name());
            ps.setObject(2, utc(c.minute()));
            ps.setLong(3, c.calls());
            ps.setLong(4, c.failures());
            ps.setLong(5, c.totalMs());
        });
    }

    /** Supprime ce qui dépasse sa durée de garde. */
    void purge(Instant actionsBefore, Instant readingsBefore) {
        jdbc.update("DELETE FROM supervision.exchanges WHERE at < ? OR (NOT action AND at < ?)",
                utc(actionsBefore), utc(readingsBefore));
        jdbc.update("DELETE FROM supervision.service_minutes WHERE minute < ?", utc(actionsBefore));
    }

    /** Début de l'historique, ou null s'il est encore vide. */
    Instant since() {
        OffsetDateTime first = jdbc.queryForObject("SELECT min(minute) FROM supervision.service_minutes",
                OffsetDateTime.class);
        return first == null ? null : first.toInstant();
    }

    List<Usage> usage(Instant from, Instant to, long bucketSeconds) {
        return jdbc.query("""
                SELECT service, floor(extract(epoch FROM minute - ?) / ?)::int AS bucket,
                       sum(calls) AS calls, sum(failures) AS failures, sum(total_ms) AS total_ms
                FROM supervision.service_minutes WHERE minute >= ? AND minute < ?
                GROUP BY 1, 2
                """, (rs, n) -> {
            ObservedService service = known(ObservedService.class, rs.getString("service"));
            return service == null ? null : new Usage(service, rs.getInt("bucket"), rs.getLong("calls"),
                    rs.getLong("failures"), rs.getLong("total_ms"));
        }, utc(from), bucketSeconds, utc(from), utc(to)).stream().filter(u -> u != null).toList();
    }

    /** @param oldestFirst ordre du rejeu ; sinon l'ordre de la liste, du plus récent au plus ancien */
    List<ExchangeView> exchanges(Filter filter, Cursor after, boolean oldestFirst, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM supervision.exchanges WHERE at >= ? AND at < ?");
        List<Object> args = new ArrayList<>(List.of(utc(filter.from()), utc(filter.to())));
        if (filter.failed()) {
            sql.append(" AND action AND result IN ('FAILED', 'INCOMPLETE')");
        } else if (!filter.everything()) {
            sql.append(" AND action");
        }
        if (filter.service() != null) {
            sql.append(" AND ? = ANY(services)");
            args.add(filter.service().name());
        }
        if (after != null) {
            sql.append(oldestFirst ? " AND (at, id) > (?, ?)" : " AND (at, id) < (?, ?)");
            args.add(utc(after.at()));
            args.add(after.id());
        }
        sql.append(oldestFirst ? " ORDER BY at, id LIMIT ?" : " ORDER BY at DESC, id DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), (rs, n) -> read(rs), args.toArray());
    }

    private ExchangeView read(ResultSet rs) throws SQLException {
        ExchangeOrigin origin = known(ExchangeOrigin.class, rs.getString("origin"));
        return new ExchangeView(rs.getLong("id"), rs.getString("request_id"),
                rs.getObject("at", OffsetDateTime.class).toInstant(),
                known(ExchangeKind.class, rs.getString("kind")), origin == null ? ExchangeOrigin.OTHER : origin,
                rs.getString("method"), rs.getString("route"), rs.getInt("http_status"), rs.getLong("duration_ms"),
                ExchangeView.Result.valueOf(rs.getString("result")), rs.getInt("sql_count"),
                parse(rs.getString("steps")));
    }

    /** Valeur retirée du code depuis l'écriture : la ligne reste lisible, sans elle. */
    private static <E extends Enum<E>> E known(Class<E> type, String name) {
        for (E value : type.getEnumConstants()) {
            if (value.name().equals(name)) {
                return value;
            }
        }
        return null;
    }

    private String write(List<ExchangeView.Step> steps) {
        try {
            return json.writeValueAsString(steps);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<ExchangeView.Step> parse(String steps) {
        try {
            return json.readValue(steps, STEPS);
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
