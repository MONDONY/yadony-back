package com.yadony.api.rewards.wheel.config;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.type.TypeFactory;
import com.yadony.api.common.AuditService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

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
 */
@Service
public class WheelConfigService {

    static final String CACHE = "wheel-config";
    static final String AUDIT_ENTITY = "REWARD_CONFIG";
    static final String AUDIT_ACTION = "WHEEL_CONFIG_UPDATED";
    private static final String VALUE_KEY = "value";

    /** Une section lue : la valeur et l'id de la version dont elle vient ({@code null} : valeurs par défaut). */
    private record Loaded(UUID versionId, Object value) {
    }

    private final RewardConfigVersionRepository repository;
    private final AuditService auditService;
    private final CacheManager cacheManager;
    private final ObjectMapper mapper;
    private final boolean postgres;

    public WheelConfigService(RewardConfigVersionRepository repository, AuditService auditService,
                              CacheManager cacheManager, ObjectMapper mapper,
                              @Value("${spring.datasource.url:}") String jdbcUrl) {
        this.repository = repository;
        this.auditService = auditService;
        this.cacheManager = cacheManager;
        this.mapper = mapper;
        this.postgres = jdbcUrl != null && jdbcUrl.startsWith("jdbc:postgresql:");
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

    /** Les réglages d'une roue, sans distinguer la normale de celle en or. */
    public WheelSettings wheel(WheelKind kind) {
        return kind == WheelKind.GOLD ? gold() : normal();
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
                .map(row -> new Loaded(row.getId(), fromStored(section, row.getConfig())))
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
     * Enregistre une nouvelle version de la section (rien n'est écrit si la valeur ne change pas). Le verrou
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

        if (postgres) {
            repository.lockSection(section.path());
        }
        Optional<RewardConfigVersionEntity> latest = repository.findFirstBySectionOrderByVersionDesc(section.path());
        Object before = latest.map(row -> fromStored(section, row.getConfig())).orElseGet(() -> defaults(section));
        if (Objects.equals(before, next)) {
            return before;
        }

        int version = latest.map(RewardConfigVersionEntity::getVersion).orElse(0) + 1;
        RewardConfigVersionEntity saved = repository.save(
                RewardConfigVersionEntity.of(section.path(), version, toStored(next), adminId));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("section", section.path());
        payload.put("version", version);
        payload.put("before", mapper.convertValue(before, Object.class));
        payload.put("after", mapper.convertValue(next, Object.class));
        auditService.log(AUDIT_ENTITY, saved.getId(), AUDIT_ACTION, adminId, payload);

        evictAfterCommit();
        return next;
    }

    // ── Normalisation et stockage ────────────────────────────────────────────────

    /** Attribue les id de lot, retire les champs de l'autre type de lot, complète les pays. */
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
            case OBJECTIVES, GOLD_SOURCES, DISPLAY -> value;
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

    private Object fromStored(WheelSection section, String raw) {
        try {
            // Sous H2 (tests) le jsonb est relu comme un texte JSON : une couche de guillemets à retirer.
            String json = raw.startsWith("\"") ? mapper.readValue(raw, String.class) : raw;
            Object value = mapper.readerFor(javaType(section)).readValue(mapper.readTree(json).get(VALUE_KEY));
            // Les montants relus d'un jsonb perdent leur échelle (1.0) : on la rétablit.
            return section == WheelSection.NORMAL || section == WheelSection.GOLD ? normalize(section, value) : value;
        } catch (IOException e) {
            throw new IllegalStateException("Version de réglage illisible pour la section " + section.path(), e);
        }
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
