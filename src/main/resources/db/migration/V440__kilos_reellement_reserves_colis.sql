-- Kilos réellement retirés du trajet par un colis matérialisé depuis un fil déjà payé alors que le trajet n'avait plus
-- assez de place (pendant au kilo de capacity_reserved_volume_m3, V385). Posé seulement pour un colis surréservé ; nul
-- partout ailleurs : le colis a pris tout son poids. Le rendu de place ne rend jamais plus que cette valeur.
ALTER TABLE bids
    ADD COLUMN capacity_reserved_kg NUMERIC(8,2);

ALTER TABLE bids
    ADD CONSTRAINT chk_bids_capacity_reserved_kg
        CHECK (capacity_reserved_kg IS NULL OR capacity_reserved_kg >= 0);
