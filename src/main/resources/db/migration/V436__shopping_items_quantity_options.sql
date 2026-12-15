-- Quantité et précisions de chaque article de la sélection (Shopping lot 2c) : combien d'exemplaires et quelle taille,
-- couleur ou détail l'expéditeur veut, vus par le voyageur avant d'accepter. Migration additive : une ligne écrite avant
-- (ou par un client qui n'envoie ni l'une ni l'autre, build #952) vaut quantité 1, sans précisions.
-- options : texte nettoyé comme le nom (caractères de format retirés, blancs regroupés), NULL quand il est vide.
ALTER TABLE shopping_parcel_items ADD COLUMN quantity SMALLINT NOT NULL DEFAULT 1;
ALTER TABLE shopping_parcel_items ADD CONSTRAINT chk_shopping_items_quantity CHECK (quantity BETWEEN 1 AND 99);
ALTER TABLE shopping_parcel_items ADD COLUMN options VARCHAR(120);
