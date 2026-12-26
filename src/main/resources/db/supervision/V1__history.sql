-- Historique de la page « En direct » de la console. Suite de migrations À PART de db/migration :
-- son journal vit dans ce schéma, donc son numéro ne dépend pas de celui des autres chantiers.
-- Aucune donnée personnelle : modèle de route, services, durées, résultat, numéro de requête.

CREATE TABLE supervision.exchanges (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- Démarrage du serveur et numéro d'ordre : un échange complété après coup remplace sa ligne.
    boot_id     UUID         NOT NULL,
    seq         BIGINT       NOT NULL,
    at          TIMESTAMPTZ  NOT NULL,
    request_id  VARCHAR(64),
    kind        VARCHAR(40),
    origin      VARCHAR(20)  NOT NULL,
    method      VARCHAR(10)  NOT NULL,
    route       VARCHAR(300) NOT NULL,
    http_status INTEGER      NOT NULL,
    duration_ms BIGINT       NOT NULL,
    result      VARCHAR(12)  NOT NULL,
    sql_count   INTEGER      NOT NULL,
    steps       JSONB        NOT NULL,
    -- Services traversés, pour filtrer sans lire les étapes.
    services    TEXT[]       NOT NULL,
    -- Action ou échec (30 jours) ; sinon lecture d'écran (7 jours).
    action      BOOLEAN      NOT NULL,
    CONSTRAINT uq_exchanges_boot_seq UNIQUE (boot_id, seq)
);

CREATE INDEX idx_exchanges_at ON supervision.exchanges (at, id);
CREATE INDEX idx_exchanges_actions_at ON supervision.exchanges (at, id) WHERE action;

CREATE TABLE supervision.service_minutes (
    service  VARCHAR(20) NOT NULL,
    minute   TIMESTAMPTZ NOT NULL,
    calls    BIGINT      NOT NULL,
    failures BIGINT      NOT NULL,
    total_ms BIGINT      NOT NULL,
    PRIMARY KEY (service, minute)
);

CREATE INDEX idx_service_minutes_minute ON supervision.service_minutes (minute);
