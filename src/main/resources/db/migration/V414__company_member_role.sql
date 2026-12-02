-- Société : rôle et magasin sur l'équipe. Un lien d'équipe est soit « voyageur » (TRAVELER, porteur de trajets,
-- tous les liens existants), soit « magasinier » (STOREKEEPER, rattaché à un magasin de la société). Le magasin est
-- obligatoire pour un magasinier et interdit pour un voyageur. Nouveau statut PENDING_CONFIRMATION : lien accepté
-- par le membre (via un lien d'invitation), en attente de la confirmation de la société.
-- Une même personne peut avoir un lien voyageur ET un lien magasinier dans la même société, mais un seul de chaque
-- (donc un seul magasin par magasinier et par société) : l'index vivant porte désormais aussi le rôle.
ALTER TABLE company_members ADD COLUMN role VARCHAR(20) NOT NULL DEFAULT 'TRAVELER';
ALTER TABLE company_members ADD COLUMN store_id UUID REFERENCES company_stores (id);

ALTER TABLE company_members
    ADD CONSTRAINT chk_company_members_role CHECK (role IN ('TRAVELER', 'STOREKEEPER'));
ALTER TABLE company_members
    ADD CONSTRAINT chk_company_members_store_role CHECK ((role = 'STOREKEEPER') = (store_id IS NOT NULL));

ALTER TABLE company_members DROP CONSTRAINT chk_company_members_status;
ALTER TABLE company_members
    ADD CONSTRAINT chk_company_members_status
        CHECK (status IN ('INVITED', 'PENDING_CONFIRMATION', 'ACCEPTED', 'REFUSED', 'REMOVED', 'LEFT'));

DROP INDEX uq_company_members_live;
CREATE UNIQUE INDEX uq_company_members_live
    ON company_members (company_id, member_id, role)
    WHERE deleted_at IS NULL AND status IN ('INVITED', 'PENDING_CONFIRMATION', 'ACCEPTED');

-- Liens vivants d'un magasin (archivage du magasin, liste des magasiniers).
CREATE INDEX idx_company_members_store ON company_members (store_id) WHERE store_id IS NOT NULL;
