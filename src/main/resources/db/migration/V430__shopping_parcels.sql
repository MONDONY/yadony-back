-- Colis « achat en ligne » : l'expéditeur commande chez un marchand et fait livrer l'achat chez le voyageur, qui le
-- réceptionne puis le transporte. Le colis reste une offre (bids) ; parcel_kind la distingue d'un colis ordinaire, et
-- tous les colis existants restent STANDARD (aucun changement de comportement).
ALTER TABLE bids ADD COLUMN parcel_kind VARCHAR(16) NOT NULL DEFAULT 'STANDARD';
ALTER TABLE bids ADD CONSTRAINT chk_bids_parcel_kind CHECK (parcel_kind IN ('STANDARD', 'SHOPPING'));

-- Les colis d'achat en ligne sont l'exception : l'index ne porte qu'eux.
CREATE INDEX idx_bids_parcel_kind_shopping ON bids (id) WHERE parcel_kind = 'SHOPPING';

-- Nouvelle provenance SHOPPING_RECEPTION (réception au domicile du voyageur), posée par le serveur seul.
-- 18 caractères : la colonne VARCHAR(20) de V404 suffit.
ALTER TABLE tracking_events DROP CONSTRAINT tracking_events_scan_method_check;
ALTER TABLE tracking_events ADD CONSTRAINT tracking_events_scan_method_check CHECK (
    scan_method IS NULL OR scan_method IN ('QR', 'MANUAL', 'DECLARATION', 'SHOPPING_RECEPTION')
);

-- Une ligne par colis d'achat en ligne : marchand, adresse de réception chez le voyageur (révélée à l'expéditeur
-- après paiement seulement, address_revealed_at), puis réception (poids, photos), report, rappels.
-- received_photo_keys : clés R2 (préfixe tracking/) séparées par des virgules. origin_announcement_id : trajet
-- d'origine quand le colis a été reporté sur un autre trajet. stray_arrival_at : colis arrivé après l'annulation.
CREATE TABLE shopping_parcels (
    id                        UUID PRIMARY KEY,
    bid_id                    UUID          NOT NULL REFERENCES bids (id),
    state                     VARCHAR(24)   NOT NULL,
    merchant_code             VARCHAR(40),
    merchant_name             VARCHAR(80)   NOT NULL,
    expected_delivery_date    DATE          NOT NULL,
    reception_label           VARCHAR(80),
    reception_street          VARCHAR(200),
    reception_extra           VARCHAR(200),
    reception_postal_code     VARCHAR(20),
    reception_city            VARCHAR(120),
    reception_country         VARCHAR(2),
    reception_recipient_name  VARCHAR(120),
    consent_at                TIMESTAMP,
    address_revealed_at       TIMESTAMP,
    received_at               TIMESTAMP,
    received_weight_kg        NUMERIC(6, 2),
    received_photo_keys       TEXT,
    received_conform          BOOLEAN,
    problem_reason            VARCHAR(32),
    problem_comment           VARCHAR(500),
    deferred_at               TIMESTAMP,
    deferral_count            INT           NOT NULL DEFAULT 0,
    origin_announcement_id    UUID,
    reminder_d2_sent_at       TIMESTAMP,
    reminder_d1_sent_at       TIMESTAMP,
    stray_arrival_at          TIMESTAMP,
    photos_purged_at          TIMESTAMP,
    created_at                TIMESTAMP     NOT NULL,
    updated_at                TIMESTAMP     NOT NULL,
    deleted_at                TIMESTAMP,
    CONSTRAINT chk_shopping_parcels_state CHECK (state IN
        ('AWAITING_CONSENT', 'CONSENTED', 'RECEIVED', 'PROBLEM', 'DEFERRED', 'RECEIVED_DEFERRED', 'CLOSED'))
);

-- Un colis vivant par offre ; la ligne d'un colis supprimé en douceur libère l'offre.
CREATE UNIQUE INDEX uq_shopping_parcels_bid_id ON shopping_parcels (bid_id) WHERE deleted_at IS NULL;

-- Tâches planifiées (rappels, annulation des reports) : seuls les colis en attente de réception.
CREATE INDEX idx_shopping_parcels_expected_delivery
    ON shopping_parcels (expected_delivery_date) WHERE state IN ('CONSENTED', 'DEFERRED');

-- Commandes passées chez le marchand pour une offre : numéro, montant, suivi, capture d'écran (clé R2, préfixe bids/).
-- capture_purged_at : date d'effacement de la capture (rétention).
CREATE TABLE shopping_orders (
    id                      UUID PRIMARY KEY,
    bid_id                  UUID           NOT NULL REFERENCES bids (id),
    order_number            VARCHAR(80)    NOT NULL,
    amount                  NUMERIC(12, 2) NOT NULL CHECK (amount > 0),
    currency                VARCHAR(3)     NOT NULL,
    expected_delivery_date  DATE,
    tracking_url            VARCHAR(500),
    capture_key             VARCHAR(300),
    capture_purged_at       TIMESTAMP,
    created_at              TIMESTAMP      NOT NULL,
    updated_at              TIMESTAMP      NOT NULL,
    deleted_at              TIMESTAMP
);

CREATE INDEX idx_shopping_orders_bid_id ON shopping_orders (bid_id);
