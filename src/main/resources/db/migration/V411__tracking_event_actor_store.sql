-- Auteur et magasin de chaque étape du suivi (spec magasins et magasiniers, §6). Remplis pour tous les nouveaux scans,
-- avec ou sans magasin, drapeau des magasins allumé ou non : actor_id = créateur, porteur ou magasinier qui a fait le
-- geste ; store_id = magasin du magasinier, sinon magasin du côté du trajet s'il en a un, sinon NULL. Les étapes
-- antérieures restent à NULL (leur auteur n'est que dans audit_log).
ALTER TABLE tracking_events ADD COLUMN actor_id UUID REFERENCES users (id);
ALTER TABLE tracking_events ADD COLUMN store_id UUID REFERENCES company_stores (id);

-- Activités d'un membre (écran 11) et colis passés par un magasin.
CREATE INDEX idx_tracking_events_actor ON tracking_events (actor_id) WHERE actor_id IS NOT NULL;
CREATE INDEX idx_tracking_events_store ON tracking_events (store_id) WHERE store_id IS NOT NULL;
