-- Colis hors Yadony : créateur du trajet (announcements.traveler_id) recopié sur le colis à sa création. La liste
-- « à confirmer » lit alors les questions dues d'un compte directement (index partiel ci-dessous), sans parcourir les
-- questions sans réponse des autres comptes. Le créateur d'un trajet ne change jamais : la copie reste juste.
ALTER TABLE external_parcels ADD COLUMN trip_creator_id UUID REFERENCES users (id);

-- Aucune ligne attendue (fonction éteinte partout) ; remplissage par prudence avant la contrainte NOT NULL.
UPDATE external_parcels p SET trip_creator_id = a.traveler_id FROM announcements a WHERE a.id = p.announcement_id;

ALTER TABLE external_parcels ALTER COLUMN trip_creator_id SET NOT NULL;

CREATE INDEX idx_external_parcels_creator_question_due
    ON external_parcels (trip_creator_id, delivery_question_due_at)
    WHERE status = 'ARRIVED' AND deleted_at IS NULL;
