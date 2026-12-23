package com.yadony.api.rewards.wheel.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.type.TypeFactory;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.support.JdbcUtils;
import org.springframework.jdbc.support.MetaDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.DatabaseMetaData;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Réglages versionnés de la roue : roues normale et en or, objectifs, sources de la roue en or, pays,
 * affichage. Chaque enregistrement ajoute une version ({@code reward_config_versions}), la dernière est en
 * vigueur. {@code versionId} permet à un tirage de garder la version dont il applique les règles.
 *
 * <p><b>Cache</b> : {@code wheel-config}, une entrée par section. Vidé APRÈS le commit de chaque écriture
 * (cf. {@code RewardSettingsService}) ; la TTL de 30 s n'est qu'un filet multi-instances.
 *
 * <p><b>Aucune version</b> (déploiement, base de test sans Flyway) : les valeurs par défaut du code, roues
 * éteintes, France seule ouverte. {@link #versionId} vaut alors {@code null}.
 *
 * <p><b>Version illisible</b> : jamais ces valeurs par défaut (elles rouvriraient un pays ou un objectif que
 * l'admin a fermé), mais {@link #closed} : tout éteint, tout fermé.
 */
@Service
public class WheelConfigService {

    static final String CACHE = "wheel-config";
    static final String AUDIT_ENTITY = "REWARD_CONFIG";
    static final String AUDIT_ACTION = "WHEEL_CONFIG_UPDATED";
    private static final String VALUE_KEY = "value";
    /** « Avant » de l'audit quand la version remplacée ne se lit pas. */
    static final String UNREADABLE = "UNREADABLE";

    /** Une section lue : la valeur et l'id de la version dont elle vient ({@code null} : valeurs par défaut). */
    private record Loaded(UUID versionId, Object value) {
    }

    private static final Logger log = LoggerFactory.getLogger(WheelConfigService.class);

    static final String CONFLICT_CODE = "reward-settings-conflict";
    private static final String CONFLICT_KEY = "problem.reward-settings-conflict";

    private final RewardConfigVersionRepository repository;
    private final AuditService auditService;
    private final CacheManager cacheManager;
    /** Lit et écrit les réglages : champs inconnus ignorés quel que soit le réglage du mapper global. */
    private final ObjectMapper mapper;
    private final DataSource dataSource;
    private volatile Boolean postgres;

    public WheelConfigService(RewardConfigVersionRepository repository, AuditService auditService,
                              CacheManager cacheManager, ObjectMapper mapper, DataSource dataSource) {
        this.repository = repository;
        this.auditService = auditService;
        this.cacheManager = cacheManager;
        this.mapper = mapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        this.dataSource = dataSource;
    }

    /** Vrai si la base réelle est PostgreSQL (verrou consultatif disponible) ; décidé sur le produit, pas sur l'URL. */
    private boolean isPostgres() {
        Boolean known = postgres;
        if (known == null) {
            try {
                String product = JdbcUtils.extractDatabaseMetaData(dataSource, DatabaseMetaData::getDatabaseProductName);
                known = "PostgreSQL".equalsIgnoreCase(product);
            } catch (MetaDataAccessException e) {
                // Rien n'est retenu : une panne passagère ne doit pas priver de verrou toutes les écritures suivantes.
                log.warn("Produit de la base illisible, pas de verrou consultatif cette fois : {}", e.getMessage());
                return false;
            }
            postgres = known;
        }
        return known;
    }

    // ── Lecture ──────────────────────────────────────────────────────────────────

    public WheelConfig normal() {
        return (WheelConfig) current(WheelSection.NORMAL);
    }

    public GoldWheelConfig gold() {
        return (GoldWheelConfig) current(WheelSection.GOLD);
    }

    @SuppressWarnings("unchecked")
    public List<ObjectiveConfig> objectives() {
        return (List<ObjectiveConfig>) current(WheelSection.OBJECTIVES);
    }

    @SuppressWarnings("unchecked")
    public List<GoldSourceConfig> goldSources() {
        return (List<GoldSourceConfig>) current(WheelSection.GOLD_SOURCES);
    }

    @SuppressWarnings("unchecked")
    public List<CountryConfig> countries() {
        return (List<CountryConfig>) current(WheelSection.COUNTRIES);
    }

    public DisplayConfig display() {
        return (DisplayConfig) current(WheelSection.DISPLAY);
    }

    /** Réglages d'une roue et leur version, lus ensemble. {@code versionId} nul : valeurs par défaut. */
    public record WheelVersion(UUID versionId, WheelSettings settings) {
    }

    /** Une seule lecture pour tout un tour : un enregistrement pendant le tour ne mélange pas deux versions. */
    public WheelVersion version(WheelKind kind) {
        Loaded loaded = load(kind.section());
        return new WheelVersion(loaded.versionId(), (WheelSettings) loaded.value());
    }

    /** Les réglages d'une roue, sans distinguer la normale de celle en or. */
    public WheelSettings wheel(WheelKind kind) {
        return kind == WheelKind.GOLD ? gold() : normal();
    }

    /** Une roue allumée a un lot en solde actif : le budget du mois peut alors fermer des lots. */
    public boolean offersWallet() {
        return Stream.<WheelSettings>of(normal(), gold()).filter(w -> Boolean.TRUE.equals(w.active()))
                .flatMap(w -> w.prizes().stream()).anyMatch(p -> p.enabled() && p.type() == PrizeType.WALLET);
    }

    /** Lots tirables et probabilité de perdre d'une roue pour un public (aide pure : {@link WheelOdds#of}). */
    public WheelOdds odds(WheelKind kind, WheelAudience audience) {
        return WheelOdds.of(wheel(kind).prizes(), audience);
    }

    /** Valeur en vigueur d'une section (type selon la section : voir {@link WheelSection#valueType()}). */
    public Object current(WheelSection section) {
        return load(section).value();
    }

    /** Id de la version en vigueur, {@code null} tant qu'aucune version n'est écrite (valeurs par défaut). */
    public UUID versionId(WheelSection section) {
        return load(section).versionId();
    }

    private Loaded load(WheelSection section) {
        Cache cache = cacheManager.getCache(CACHE);
        if (cache != null) {
            Loaded cached = cache.get(section.path(), Loaded.class);
            if (cached != null) {
                return cached;
            }
        }
        Loaded loaded = repository.findFirstBySectionOrderByVersionDesc(section.path())
                .map(row -> new Loaded(row.getId(), readable(section, row.getConfig()).orElseGet(() -> closed(section))))
                .orElseGet(() -> new Loaded(null, defaults(section)));
        if (cache != null) {
            cache.put(section.path(), loaded);
        }
        return loaded;
    }

    private static Object defaults(WheelSection section) {
        return switch (section) {
            case NORMAL -> WheelConfig.defaults();
            case GOLD -> GoldWheelConfig.defaults();
            case OBJECTIVES -> ObjectiveConfig.defaults();
            case GOLD_SOURCES -> GoldSourceConfig.defaults();
            case COUNTRIES -> CountryConfig.defaults();
            case DISPLAY -> DisplayConfig.defaults();
        };
    }

    /** Repli d'une version illisible : les nombres par défaut, mais aucune roue, aucun pays, rien d'actif. */
    private static Object closed(WheelSection section) {
        return switch (section) {
            case NORMAL -> {
                WheelConfig d = WheelConfig.defaults();
                yield new WheelConfig(false, d.chances(), d.cooldownMinutes(), d.monthlyWinCap(), d.minAge(),
                        d.chancesExpiryDays(), inactive(d.prizes()));
            }
            case GOLD -> {
                GoldWheelConfig d = GoldWheelConfig.defaults();
                yield new GoldWheelConfig(false, d.chances(), d.monthlyWinCap(), d.monthlyWalletWinCap(), d.minAge(),
                        d.chancesExpiryDays(), inactive(d.prizes()));
            }
            case OBJECTIVES -> ObjectiveConfig.defaults().stream()
                    .map(o -> new ObjectiveConfig(o.type(), o.chances(), false)).toList();
            case GOLD_SOURCES -> GoldSourceConfig.defaults().stream()
                    .map(g -> new GoldSourceConfig(g.type(), g.chances(), false)).toList();
            case COUNTRIES -> CountryConfig.defaults().stream()
                    .map(c -> CountryConfig.of(c.callingCode(), false)).toList();
            case DISPLAY -> {
                DisplayConfig d = DisplayConfig.defaults();
                yield new DisplayConfig(d.maxPerDay(), d.laterBeforePause(), d.pauseDays(), d.moments().stream()
                        .map(m -> new DisplayConfig.MomentConfig(m.moment(), m.content(), m.delaySeconds(),
                                m.frequency(), false)).toList());
            }
        };
    }

    private static List<PrizeConfig> inactive(List<PrizeConfig> prizes) {
        return prizes.stream().map(p -> new PrizeConfig(p.id(), p.type(), p.percent(), p.amount(), p.validityDays(),
                p.probabilityBp(), p.audience(), false)).toList();
    }

    // ── Écriture ─────────────────────────────────────────────────────────────────

    /**
     * Lit le corps JSON d'une section. Un champ absent donne {@code null} (refusé ensuite par la validation
     * avec son chemin) ; une valeur de mauvais type ou d'énumération inconnue, un 422 avec le chemin.
     */
    public Object parse(WheelSection section, JsonNode body) {
        try {
            return mapper.readerFor(javaType(section)).readValue(body);
        } catch (JsonMappingException e) {
            throw WheelConfigValidator.invalid(pathOf(section, e), "valeur attendue");
        } catch (IOException e) {
            throw WheelConfigValidator.invalid(section.field(), "valeur attendue");
        }
    }

    /**
     * Enregistre une nouvelle version de la section (rien n'est écrit si la valeur ne change pas ; une dernière
     * version illisible est toujours remplacée, et l'audit le dit à la place de l'ancienne valeur). Le verrou
     * consultatif de la section est pris avant de lire la dernière version : deux administrateurs ne
     * produisent jamais deux fois le même numéro. Les id de lot absents sont attribués ici.
     *
     * @return la section enregistrée, normalisée (id de lot, pays complétés)
     * @throws com.yadony.api.common.YadonyBusinessException 422 {@code reward-settings-invalid}, propriété {@code field}
     */
    @Transactional
    public Object update(WheelSection section, Object value, UUID adminId) {
        WheelConfigValidator.validate(section, value);
        Object next = normalize(section, value);

        if (isPostgres()) {
            repository.lockSection(section.path());
        }
        Optional<RewardConfigVersionEntity> latest = repository.findFirstBySectionOrderByVersionDesc(section.path());
        Optional<Object> before = latest.isEmpty() ? Optional.of(defaults(section))
                : readable(section, latest.get().getConfig());
        if (before.isPresent() && Objects.equals(before.get(), next)) {
            return before.get();
        }

        int version = latest.map(RewardConfigVersionEntity::getVersion).orElse(0) + 1;
        RewardConfigVersionEntity saved;
        try {
            // saveAndFlush : une violation d'unicité (autre instance, base sans verrou) sort ici, pas au commit.
            saved = repository.saveAndFlush(
                    RewardConfigVersionEntity.of(section.path(), version, toStored(next), adminId));
        } catch (DataIntegrityViolationException e) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, CONFLICT_CODE, CONFLICT_KEY,
                    Map.of("section", section.path()), section.path());
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("section", section.path());
        payload.put("version", version);
        payload.put("before", before.map(v -> mapper.convertValue(v, Object.class)).orElse(UNREADABLE));
        payload.put("after", mapper.convertValue(next, Object.class));
        auditService.log(AUDIT_ENTITY, saved.getId(), AUDIT_ACTION, adminId, payload);

        evictAfterCommit();
        return next;
    }

    // ── Normalisation et stockage ────────────────────────────────────────────────

    /**
     * Forme d'enregistrement : id de lot attribués, champs de l'autre type de lot retirés, pays complétés,
     * listes immuables (la valeur est partagée par le cache : personne ne doit pouvoir la modifier).
     */
    @SuppressWarnings("unchecked")
    private static Object normalize(WheelSection section, Object value) {
        return switch (section) {
            case NORMAL -> {
                WheelConfig c = (WheelConfig) value;
                yield new WheelConfig(c.active(), c.chances(), c.cooldownMinutes(), c.monthlyWinCap(), c.minAge(),
                        c.chancesExpiryDays(), normalizePrizes(c.prizes()));
            }
            case GOLD -> {
                GoldWheelConfig c = (GoldWheelConfig) value;
                yield new GoldWheelConfig(c.active(), c.chances(), c.monthlyWinCap(), c.monthlyWalletWinCap(),
                        c.minAge(), c.chancesExpiryDays(), normalizePrizes(c.prizes()));
            }
            case COUNTRIES -> ((List<CountryConfig>) value).stream()
                    .map(c -> CountryConfig.of(c.callingCode(), c.open())).toList();
            case OBJECTIVES, GOLD_SOURCES -> List.copyOf((List<?>) value);
            case DISPLAY -> {
                DisplayConfig d = (DisplayConfig) value;
                yield new DisplayConfig(d.maxPerDay(), d.laterBeforePause(), d.pauseDays(), List.copyOf(d.moments()));
            }
        };
    }

    private static List<PrizeConfig> normalizePrizes(List<PrizeConfig> prizes) {
        List<PrizeConfig> out = new ArrayList<>(prizes.size());
        for (PrizeConfig p : prizes) {
            UUID id = p.id() != null ? p.id() : UUID.randomUUID();
            out.add(p.type() == PrizeType.WALLET
                    ? new PrizeConfig(id, p.type(), null, p.amount().setScale(2, RoundingMode.HALF_UP), null,
                            p.probabilityBp(), p.audience(), p.active())
                    : new PrizeConfig(id, p.type(), p.percent(), null, p.validityDays(), p.probabilityBp(),
                            p.audience(), p.active()));
        }
        return List.copyOf(out);
    }

    /** {@code {"value": <section>}} en JSON, la forme de {@code reward_config_versions.config}. */
    String toStored(Object value) {
        ObjectNode stored = mapper.createObjectNode();
        stored.set(VALUE_KEY, mapper.valueToTree(value));
        return stored.toString();
    }

    /**
     * Relit une version. Tolérant : un nombre absent prend la valeur par défaut de la section, un « actif » ou
     * « ouvert » absent vaut non, un lot incomplet est ignoré. Vide si la version est illisible (journal ERROR) :
     * jamais d'exception pour l'appelant, qui applique {@link #closed}.
     */
    private Optional<Object> readable(WheelSection section, String raw) {
        try {
            // Sous H2 (tests) le jsonb est relu comme un texte JSON : une couche de guillemets à retirer.
            String json = raw.startsWith("\"") ? mapper.readValue(raw, String.class) : raw;
            JsonNode stored = mapper.readTree(json).get(VALUE_KEY);
            Object value = switch (section) {
                case NORMAL, GOLD, DISPLAY -> readObject(section, stored);
                case OBJECTIVES, GOLD_SOURCES, COUNTRIES -> readList(section, stored);
            };
            return Optional.of(normalize(section, value));
        } catch (IOException | RuntimeException e) {
            log.error("Version de réglage illisible pour la section {} : tout est éteint", section.path(), e);
            return Optional.empty();
        }
    }

    /** Repli fermé recouvert champ par champ par les champs présents de la version stockée. */
    private Object readObject(WheelSection section, JsonNode stored) throws IOException {
        if (stored == null || !stored.isObject()) {
            throw new IOException("objet attendu");
        }
        ObjectNode merged = (ObjectNode) mapper.valueToTree(closed(section));
        stored.fields().forEachRemaining(e -> {
            if (!e.getValue().isNull()) {
                merged.set(e.getKey(), e.getValue());
            }
        });
        JsonNode prizes = merged.get("prizes");
        if (prizes != null && prizes.isArray()) {
            for (int i = 0; i < prizes.size(); i++) {
                if (prizes.get(i).isObject() && prizes.get(i).path("id").isMissingNode()) {
                    // Id stable d'une lecture à l'autre pour un lot stocké sans id.
                    ((ObjectNode) prizes.get(i)).put("id", UUID.nameUUIDFromBytes(
                            ("stored-prize-" + section.path() + "-" + i).getBytes(StandardCharsets.UTF_8)).toString());
                }
                if (prizes.get(i).isObject() && !prizes.get(i).hasNonNull("active")) {
                    ((ObjectNode) prizes.get(i)).put("active", false);
                }
            }
        }
        Object value = mapper.readerFor(javaType(section)).readValue(merged);
        return switch (section) {
            case NORMAL -> {
                WheelConfig c = (WheelConfig) value;
                yield new WheelConfig(c.active(), c.chances(), c.cooldownMinutes(), c.monthlyWinCap(), c.minAge(),
                        c.chancesExpiryDays(), usablePrizes(c.prizes(), false));
            }
            case GOLD -> {
                GoldWheelConfig c = (GoldWheelConfig) value;
                yield new GoldWheelConfig(c.active(), c.chances(), c.monthlyWinCap(), c.monthlyWalletWinCap(),
                        c.minAge(), c.chancesExpiryDays(), usablePrizes(c.prizes(), true));
            }
            default -> completeMoments((DisplayConfig) value);
        };
    }

    private static List<PrizeConfig> usablePrizes(List<PrizeConfig> prizes, boolean gold) {
        return prizes.stream().filter(p -> WheelConfigValidator.prizeUsable(p, gold)).toList();
    }

    /** Un champ absent reprend celui du moment par défaut, sauf {@code active} : absent, le moment est éteint. */
    private static DisplayConfig completeMoments(DisplayConfig d) {
        Map<DisplayConfig.Moment, DisplayConfig.MomentConfig> defaults = new java.util.EnumMap<>(DisplayConfig.Moment.class);
        DisplayConfig.defaults().moments().forEach(m -> defaults.put(m.moment(), m));
        List<DisplayConfig.MomentConfig> moments = new ArrayList<>();
        for (DisplayConfig.MomentConfig m : d.moments()) {
            if (m == null || m.moment() == null) {
                continue;
            }
            DisplayConfig.MomentConfig fallback = defaults.get(m.moment());
            DisplayConfig.Content content = m.content() != null ? m.content() : fallback == null ? null : fallback.content();
            Integer delay = m.delaySeconds() != null ? m.delaySeconds() : fallback == null ? null : fallback.delaySeconds();
            DisplayConfig.Frequency frequency = m.frequency() != null ? m.frequency()
                    : fallback == null ? null : fallback.frequency();
            if (content != null && delay != null && frequency != null) {
                moments.add(new DisplayConfig.MomentConfig(m.moment(), content, delay, frequency,
                        Boolean.TRUE.equals(m.active())));
            }
        }
        return new DisplayConfig(d.maxPerDay(), d.laterBeforePause(), d.pauseDays(), moments);
    }

    /** Section en tableau : une ligne sans type est ignorée ; sans « actif » ou « ouvert », elle est éteinte. */
    @SuppressWarnings("unchecked")
    private Object readList(WheelSection section, JsonNode stored) throws IOException {
        if (stored == null || !stored.isArray()) {
            throw new IOException("tableau attendu");
        }
        List<Object> rows = mapper.readerFor(javaType(section)).readValue(stored);
        return rows.stream().map(row -> switch (row) {
            case ObjectiveConfig o when o.type() != null -> new ObjectiveConfig(o.type(),
                    o.chances() != null ? o.chances() : ObjectiveConfig.defaults().stream()
                            .filter(d -> d.type() == o.type()).findFirst().orElseThrow().chances(),
                    Boolean.TRUE.equals(o.active()));
            case GoldSourceConfig g when g.type() != null -> new GoldSourceConfig(g.type(),
                    g.chances() != null ? g.chances() : GoldSourceConfig.defaults().stream()
                            .filter(d -> d.type() == g.type()).findFirst().orElseThrow().chances(),
                    Boolean.TRUE.equals(g.active()));
            case CountryConfig c when c.callingCode() != null && CountryConfig.KNOWN.containsKey(c.callingCode()) ->
                    CountryConfig.of(c.callingCode(), Boolean.TRUE.equals(c.open()));
            case null, default -> null;
        }).filter(Objects::nonNull).toList();
    }

    private JavaType javaType(WheelSection section) {
        TypeFactory types = mapper.getTypeFactory();
        return switch (section) {
            case NORMAL -> types.constructType(WheelConfig.class);
            case GOLD -> types.constructType(GoldWheelConfig.class);
            case OBJECTIVES -> types.constructCollectionType(List.class, ObjectiveConfig.class);
            case GOLD_SOURCES -> types.constructCollectionType(List.class, GoldSourceConfig.class);
            case COUNTRIES -> types.constructCollectionType(List.class, CountryConfig.class);
            case DISPLAY -> types.constructType(DisplayConfig.class);
        };
    }

    /** Chemin du champ en cause : {@code prizes[1].type}, avec le nom de la section en tête pour un tableau. */
    private static String pathOf(WheelSection section, JsonMappingException e) {
        StringBuilder path = new StringBuilder();
        for (JsonMappingException.Reference ref : e.getPath()) {
            if (ref.getFieldName() != null) {
                if (!path.isEmpty()) {
                    path.append('.');
                }
                path.append(ref.getFieldName());
            } else if (ref.getIndex() >= 0) {
                path.append('[').append(ref.getIndex()).append(']');
            }
        }
        boolean arraySection = List.class.equals(section.valueType());
        if (path.isEmpty()) {
            return section.field();
        }
        return arraySection ? section.field() + path : path.toString();
    }

    // ── Cache ────────────────────────────────────────────────────────────────────

    private void evictAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict();
                }
            });
        } else {
            evict();
        }
    }

    private void evict() {
        Cache cache = cacheManager.getCache(CACHE);
        if (cache != null) {
            cache.clear();
        }
    }
}
