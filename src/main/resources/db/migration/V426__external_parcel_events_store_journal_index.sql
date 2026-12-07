-- Journal du jour d'un magasin (guichet) : étapes des colis hors Yadony faites à ce magasin dans une fenêtre de temps
-- (ExternalParcelEventRepository#findJournal : store_id = ? AND occurred_at >= ? AND occurred_at < ?). Index partiel :
-- seules les étapes faites à un magasin y figurent, les autres (trajet sans magasin de ce côté) n'y entrent pas.
CREATE INDEX idx_external_parcel_events_store_time
    ON external_parcel_events (store_id, occurred_at)
    WHERE store_id IS NOT NULL;
