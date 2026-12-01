-- Remise et livraison confirmées : une partie déclare que le colis a changé de main, l'autre confirme
-- ou dit « pas reçu ». Toutes les dates sont en UTC (TIMESTAMP sans fuseau, comme BaseEntity).
CREATE TABLE handover_declarations (
    id                    UUID PRIMARY KEY,
    bid_id                UUID         NOT NULL,
    announcement_id       UUID         NOT NULL,
    stage                 VARCHAR(20)  NOT NULL,
    declared_by           VARCHAR(20)  NOT NULL,
    -- Vide tant que la question posée au déclarant (ASKED) n'a pas reçu de réponse.
    declarer_id           UUID,
    status                VARCHAR(20)  NOT NULL,
    declared_at           TIMESTAMP,
    responded_at          TIMESTAMP,
    response_photo_key    VARCHAR(512),
    declaration_photo_key VARCHAR(512),
    -- Livraison seulement : à cette échéance, une déclaration restée sans réponse vaut confirmation.
    auto_confirm_at       TIMESTAMP,
    reminder_count        INTEGER      NOT NULL DEFAULT 0,
    next_reminder_at      TIMESTAMP,
    dispute_id            UUID,
    -- Type du litige ouvert par cette déclaration (démenti, contestation, escalade) : retiré si une preuve arrive.
    dispute_type          VARCHAR(50),
    -- Le destinataire du colis a vu l'avis « pas reçu » : il ne s'affiche qu'une fois.
    notice_acknowledged_at TIMESTAMP,
    created_at            TIMESTAMP    NOT NULL,
    updated_at            TIMESTAMP    NOT NULL,
    deleted_at            TIMESTAMP,
    CONSTRAINT fk_handover_declarations_bid FOREIGN KEY (bid_id) REFERENCES bids (id),
    CONSTRAINT handover_declarations_stage_check CHECK (stage IN ('HANDOVER', 'DELIVERY')),
    CONSTRAINT handover_declarations_declared_by_check CHECK (declared_by IN ('SENDER', 'TRAVELER')),
    CONSTRAINT handover_declarations_status_check CHECK (status IN
        ('ASKED', 'PENDING', 'CONFIRMED', 'AUTO_CONFIRMED', 'DENIED', 'CONTESTED', 'WITHDRAWN', 'SUPERSEDED'))
);

-- Une seule déclaration ouverte par colis et par étape.
CREATE UNIQUE INDEX uq_open_declaration_per_bid_stage
    ON handover_declarations (bid_id, stage)
    WHERE status IN ('ASKED', 'PENDING', 'DENIED') AND deleted_at IS NULL;

CREATE INDEX ix_handover_declarations_next_reminder
    ON handover_declarations (next_reminder_at)
    WHERE status IN ('ASKED', 'PENDING', 'DENIED');

-- Dernière fois où l'utilisateur a consulté sa liste « à confirmer » (pastille de l'accueil).
ALTER TABLE users ADD COLUMN pending_confirmations_seen_at TIMESTAMP NULL;

-- Nouvelle provenance DECLARATION : 11 caractères, la colonne VARCHAR(10) de V269 est trop étroite.
ALTER TABLE tracking_events ALTER COLUMN scan_method TYPE VARCHAR(20);
ALTER TABLE tracking_events DROP CONSTRAINT tracking_events_scan_method_check;
ALTER TABLE tracking_events ADD CONSTRAINT tracking_events_scan_method_check CHECK (
    scan_method IS NULL OR scan_method IN ('QR', 'MANUAL', 'DECLARATION')
);
