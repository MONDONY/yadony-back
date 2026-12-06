-- Colis hors Yadony : un colis déposé en magasin de départ, confié à un voyageur d'un trajet, sans passer par une
-- offre (bids). Il a son propre numéro de suivi DON- (partagé avec les bids, cf. TrackingNumberAllocator), un lien
-- public de suivi (jeton chiffré réutilisable pour repartager, empreinte SHA-256 pour la recherche) et une photo.
-- Les noms et téléphones des deux parties sont chiffrés (EncryptedStringConverter) ; les colonnes *_phone_key portent
-- l'empreinte HMAC du numéro en chiffres seuls (même fonction que les réceptions, calculée par PhonePort.digitsKey)
-- pour rattacher le colis à un compte sans jamais déchiffrer. sender_user_id / recipient_user_id sont renseignés
-- quand un compte Yadony porte ce numéro. anonymized_at : date d'effacement des données personnelles (rétention).
CREATE TABLE external_parcels (
    id                        UUID PRIMARY KEY,
    announcement_id           UUID          NOT NULL REFERENCES announcements (id),
    created_by                UUID          NOT NULL REFERENCES users (id),
    tracking_number           VARCHAR(12)   NOT NULL,
    public_token_enc          TEXT          NOT NULL,
    public_token_hash         VARCHAR(64)   NOT NULL UNIQUE,
    photo_key                 VARCHAR(500)  NOT NULL,
    weight_kg                 NUMERIC(6, 2) NOT NULL CHECK (weight_kg > 0),
    content_category          VARCHAR(40)   NOT NULL,
    sender_name_enc           TEXT,
    sender_phone_enc          TEXT,
    sender_phone_key          VARCHAR(64),
    recipient_name_enc        TEXT,
    recipient_phone_enc       TEXT,
    recipient_phone_key       VARCHAR(64),
    sender_user_id            UUID REFERENCES users (id),
    recipient_user_id         UUID REFERENCES users (id),
    status                    VARCHAR(24)   NOT NULL,
    arrived_at                TIMESTAMP,
    delivered_at              TIMESTAMP,
    delivery_question_due_at  TIMESTAMP,
    anonymized_at             TIMESTAMP,
    created_at                TIMESTAMP     NOT NULL,
    updated_at                TIMESTAMP     NOT NULL,
    deleted_at                TIMESTAMP,
    CONSTRAINT chk_external_parcels_status CHECK (status IN
        ('AT_DEPARTURE_STORE', 'WITH_TRAVELER', 'ARRIVED', 'DELIVERED', 'RETURNED', 'CANCELLED'))
);

-- Un numéro de suivi vivant est unique ; celui d'une ligne supprimée en douceur redevient libre.
CREATE UNIQUE INDEX uq_external_parcels_tracking_number
    ON external_parcels (tracking_number) WHERE deleted_at IS NULL;

CREATE INDEX idx_external_parcels_announcement ON external_parcels (announcement_id);
CREATE INDEX idx_external_parcels_sender_phone_key ON external_parcels (sender_phone_key);
CREATE INDEX idx_external_parcels_recipient_phone_key ON external_parcels (recipient_phone_key);

-- Tâche de la question « le colis est-il livré ? » : seuls les colis arrivés et à échéance.
CREATE INDEX idx_external_parcels_delivery_question_due
    ON external_parcels (delivery_question_due_at) WHERE status = 'ARRIVED';

-- Historique d'un colis hors Yadony : une ligne par étape (acteur, magasin éventuel, instant).
CREATE TABLE external_parcel_events (
    id                  UUID PRIMARY KEY,
    external_parcel_id  UUID        NOT NULL REFERENCES external_parcels (id),
    type                VARCHAR(24) NOT NULL,
    actor_id            UUID,
    store_id            UUID REFERENCES company_stores (id),
    occurred_at         TIMESTAMP   NOT NULL,
    created_at          TIMESTAMP   NOT NULL,
    updated_at          TIMESTAMP   NOT NULL,
    deleted_at          TIMESTAMP,
    CONSTRAINT chk_external_parcel_events_type CHECK (type IN
        ('CREATED', 'HANDED_TO_TRAVELER', 'ARRIVED', 'DELIVERED', 'RETURNED', 'CANCELLED'))
);

CREATE INDEX idx_external_parcel_events_parcel ON external_parcel_events (external_parcel_id);
