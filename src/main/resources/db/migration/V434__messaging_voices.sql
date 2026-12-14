-- Messages vocaux dans la messagerie (YADO-2249), sur le modèle des photos (V295).
--
-- Le message lui-même vit dans Firestore (écrit par le back, jamais par le client). Cette
-- table est la source de vérité côté serveur pour l'objet R2 qu'il porte : l'endpoint de
-- lecture y prend la clé (jamais dans le document Firestore, modifiable par un client), et
-- la purge y trouve ce qu'elle doit effacer sans parcourir Firestore.
--
-- Un vocal dure de 1 à 60 secondes. La durée est déclarée par le client (affichage seulement) ;
-- la vraie limite côté serveur est la taille du fichier (size_bytes, 2 Mio maximum).
--
-- Pas de clé étrangère vers conversations : la purge définitive d'une conversation (les deux
-- parties l'ont supprimée) efface la ligne conversation, alors que celles-ci doivent rester
-- pour tracer la purge (purged_at).
CREATE TABLE messaging_voices (
    id                   UUID PRIMARY KEY,
    conversation_id      UUID         NOT NULL,
    bid_id               UUID         NOT NULL,
    firestore_message_id VARCHAR(40)  NOT NULL,
    sender_id            UUID         NOT NULL,
    voice_key            VARCHAR(255) NOT NULL,
    duration_ms          INTEGER      NOT NULL,
    size_bytes           INTEGER      NOT NULL,
    purged_at            TIMESTAMP,
    created_at           TIMESTAMP    NOT NULL,
    updated_at           TIMESTAMP    NOT NULL,
    deleted_at           TIMESTAMP,
    CONSTRAINT uq_messaging_voices_message UNIQUE (conversation_id, firestore_message_id),
    CONSTRAINT chk_messaging_voices_duration CHECK (duration_ms BETWEEN 1000 AND 60000),
    CONSTRAINT chk_messaging_voices_size CHECK (size_bytes > 0 AND size_bytes <= 2097152)
);

-- La purge ne lit que les vocaux encore présents, regroupés par bid.
CREATE INDEX idx_messaging_voices_live_bid ON messaging_voices (bid_id)
    WHERE purged_at IS NULL AND deleted_at IS NULL;
