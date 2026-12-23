package com.yadony.api.rewards.wheel.config;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Une version d'une section de réglage de la roue, écrite une fois et jamais modifiée (trigger en base) :
 * pas de {@code deleted_at}. La dernière version d'une section est celle en vigueur.
 *
 * <p>{@code config} est un {@code jsonb} {@code {"value": ...}}, tenu en {@code String} : un {@code Map} se
 * relit sous PostgreSQL mais pas sous H2 (la chaîne y est stockée comme un texte JSON, cf. {@code StoreEntity}).
 * {@code @JdbcTypeCode(SqlTypes.JSON)} est obligatoire : sans lui Postgres refuse le varchar.
 */
@Entity
@Table(name = "reward_config_versions",
        uniqueConstraints = @UniqueConstraint(name = "uq_reward_config_versions_section_version",
                columnNames = {"section", "version"}))
public class RewardConfigVersionEntity {

    @Id
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(nullable = false, updatable = false, length = 20)
    private String section;

    @Column(nullable = false, updatable = false)
    private Integer version;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, updatable = false, columnDefinition = "jsonb")
    private String config;

    @Column(name = "created_by", updatable = false)
    private UUID createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt = LocalDateTime.now(ZoneOffset.UTC);

    protected RewardConfigVersionEntity() {
        // Hibernate
    }

    public static RewardConfigVersionEntity of(String section, int version, String config, UUID createdBy) {
        RewardConfigVersionEntity e = new RewardConfigVersionEntity();
        e.id = UUID.randomUUID();
        e.section = section;
        e.version = version;
        e.config = config;
        e.createdBy = createdBy;
        return e;
    }

    public UUID getId() { return id; }
    public String getSection() { return section; }
    public Integer getVersion() { return version; }
    /** Le JSON brut ; sous H2 (tests), il est relu entouré d'une couche de guillemets que le service retire. */
    public String getConfig() { return config; }
    public UUID getCreatedBy() { return createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}
