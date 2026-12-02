-- Passage 3 (spec magasins et magasiniers, §6, point tranché 3) : un colis n'est reçu qu'une fois au magasin
-- d'arrivée. Le verrou du colis sérialise déjà deux scans simultanés ; cet index est le filet (le second insert
-- échoue, TrackingController relit l'étape gagnante et la renvoie comme un rejeu). Même forme que
-- uq_tracking_one_depart_per_bid (V48).
CREATE UNIQUE INDEX uq_tracking_one_store_arrival_per_bid
    ON tracking_events (bid_id)
    WHERE event_type = 'STORE_ARRIVAL';
