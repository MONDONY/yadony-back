-- Shopping lot 3 : qui passe la commande chez le marchand, et boutique de chaque article de la sélection.
-- purchaser : SENDER (l'expéditeur commande et fait livrer chez le voyageur, seul mode construit) ou TRAVELER (le
-- voyageur achète pour l'expéditeur : réservé, refusé par l'API en 422 shopping-purchaser-not-supported). Les fiches
-- existantes valent SENDER.
-- merchant_code : code de la boutique de la vitrine d'où vient l'article ; NULL pour un « Autre site » ou un ancien build.
-- Migration additive.
ALTER TABLE shopping_parcels ADD COLUMN purchaser VARCHAR(16) NOT NULL DEFAULT 'SENDER';
ALTER TABLE shopping_parcels ADD CONSTRAINT chk_shopping_parcels_purchaser CHECK (purchaser IN ('SENDER', 'TRAVELER'));
ALTER TABLE shopping_parcel_items ADD COLUMN merchant_code VARCHAR(40);
