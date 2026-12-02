-- Société : magasins (lieux de dépôt et de retrait des colis). Un magasin appartient à une société (un
-- users.id, GP Pro avec raison sociale) ; il porte une adresse et des coordonnées, un fuseau IANA, des
-- horaires par jour (jsonb : monday..sunday, chaque jour une liste d'au plus 3 plages {"open","close"} en
-- HH:mm, liste vide = fermé) et un téléphone facultatif en E.164, jamais renvoyé dans une réponse publique.
-- Statut ACTIVE puis ARCHIVED (un magasin archivé n'est plus proposé mais reste lisible pour l'historique) ;
-- deleted_at reste le soft delete du dépôt. Le plafond de magasins actifs par société est tenu par le service.
CREATE TABLE company_stores (
    id             UUID PRIMARY KEY,
    company_id     UUID          NOT NULL REFERENCES users (id),
    name           VARCHAR(80)   NOT NULL,
    address_label  VARCHAR(500)  NOT NULL,
    city           VARCHAR(120)  NOT NULL,
    country        VARCHAR(2)    NOT NULL,
    lat            DECIMAL(9, 6) NOT NULL,
    lng            DECIMAL(9, 6) NOT NULL,
    phone_e164     VARCHAR(16),
    timezone       VARCHAR(64)   NOT NULL,
    opening_hours  JSONB         NOT NULL,
    status         VARCHAR(20)   NOT NULL,
    created_at     TIMESTAMP     NOT NULL,
    updated_at     TIMESTAMP     NOT NULL,
    deleted_at     TIMESTAMP,
    CONSTRAINT chk_company_stores_status CHECK (status IN ('ACTIVE', 'ARCHIVED')),
    CONSTRAINT chk_company_stores_lat CHECK (lat BETWEEN -90 AND 90),
    CONSTRAINT chk_company_stores_lng CHECK (lng BETWEEN -180 AND 180)
);

-- Liste et comptage des magasins actifs d'une société.
CREATE INDEX idx_company_stores_company_active
    ON company_stores (company_id)
    WHERE deleted_at IS NULL AND status = 'ACTIVE';
