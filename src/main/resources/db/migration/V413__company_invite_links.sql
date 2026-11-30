-- Société : liens d'invitation envoyés par WhatsApp (spec §3, règle 11). Un lien invite à rejoindre l'équipe comme
-- voyageur (TRAVELER) ou comme magasinier (STOREKEEPER, rattaché à un magasin de la société). Le jeton (32 octets
-- aléatoires, base64url) n'est JAMAIS stocké : seule son empreinte SHA-256 en hexadécimal (64 caractères) l'est.
-- Usage unique (used_at, used_by), valable 7 jours (expires_at), révocable (revoked_at). Accepter crée un lien
-- d'équipe en PENDING_CONFIRMATION, que la société confirme ou refuse. Le plafond de liens actifs par société est
-- tenu par le service (verrou de la ligne de la société).
CREATE TABLE company_invite_links (
    id          UUID PRIMARY KEY,
    company_id  UUID        NOT NULL REFERENCES users (id),
    role        VARCHAR(20) NOT NULL,
    store_id    UUID REFERENCES company_stores (id),
    token_hash  CHAR(64)    NOT NULL,
    expires_at  TIMESTAMPTZ NOT NULL,
    used_at     TIMESTAMPTZ,
    used_by     UUID REFERENCES users (id),
    revoked_at  TIMESTAMPTZ,
    created_at  TIMESTAMP   NOT NULL,
    updated_at  TIMESTAMP   NOT NULL,
    deleted_at  TIMESTAMP,
    CONSTRAINT uq_company_invite_links_token UNIQUE (token_hash),
    CONSTRAINT chk_company_invite_links_role CHECK (role IN ('TRAVELER', 'STOREKEEPER')),
    CONSTRAINT chk_company_invite_links_store_role CHECK ((role = 'STOREKEEPER') = (store_id IS NOT NULL)),
    CONSTRAINT chk_company_invite_links_used CHECK ((used_at IS NULL) = (used_by IS NULL))
);

-- Liens ouverts d'une société (liste, plafond).
CREATE INDEX idx_company_invite_links_company_open
    ON company_invite_links (company_id)
    WHERE deleted_at IS NULL AND used_at IS NULL AND revoked_at IS NULL;

-- Liens ouverts d'un magasin (révocation à l'archivage du magasin).
CREATE INDEX idx_company_invite_links_store
    ON company_invite_links (store_id)
    WHERE store_id IS NOT NULL;
