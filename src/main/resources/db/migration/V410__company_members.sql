-- Société : équipe « Mes voyageurs ». Une société invite un voyageur par son identifiant ; le lien vit
-- INVITED -> ACCEPTED, puis REMOVED (retiré par la société) ou LEFT (quitté par le voyageur) ; REFUSED si
-- le voyageur décline. Un voyageur peut appartenir à plusieurs sociétés. Après REFUSED, REMOVED ou LEFT,
-- une nouvelle invitation crée une nouvelle ligne : l'historique reste.
CREATE TABLE company_members (
    id            UUID PRIMARY KEY,
    company_id    UUID        NOT NULL REFERENCES users(id),
    member_id     UUID        NOT NULL REFERENCES users(id),
    status        VARCHAR(20) NOT NULL,
    invited_at    TIMESTAMPTZ NOT NULL,
    responded_at  TIMESTAMPTZ,
    created_at    TIMESTAMP   NOT NULL,
    updated_at    TIMESTAMP   NOT NULL,
    deleted_at    TIMESTAMP,
    CONSTRAINT chk_company_members_status
        CHECK (status IN ('INVITED', 'ACCEPTED', 'REFUSED', 'REMOVED', 'LEFT')),
    CONSTRAINT chk_company_members_not_self CHECK (company_id <> member_id)
);

CREATE INDEX idx_company_members_company ON company_members (company_id);
CREATE INDEX idx_company_members_member ON company_members (member_id);

-- Un seul lien vivant (INVITED ou ACCEPTED) par société et par voyageur.
CREATE UNIQUE INDEX uq_company_members_live
    ON company_members (company_id, member_id)
    WHERE deleted_at IS NULL AND status IN ('INVITED', 'ACCEPTED');
