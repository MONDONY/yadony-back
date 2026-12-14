-- Articles de la sélection d'un achat en ligne (Shopping lot 2b) : ce que l'expéditeur a choisi chez le marchand, joint
-- à la demande pour que le voyageur voie, avant d'accepter, la photo, le nom, le prix et le lien de chaque article.
-- Au plus 20 articles par demande (position 0 à 19). Prix facultatif, mais jamais sans sa devise (ni l'inverse).
-- image_key : clé R2 de la photo de l'article, téléversée par l'expéditeur (bids/{senderId}/), servie en URL signée ;
-- image_purged_at : marqueur de purge de cette photo (rétention), comme cart_capture_purged_at pour la capture du panier.
-- Une reprise remplace les articles : les anciens sont supprimés en douceur et détachés de leur image.
CREATE TABLE shopping_parcel_items (
    id              UUID PRIMARY KEY,
    bid_id          UUID           NOT NULL REFERENCES bids (id),
    position        SMALLINT       NOT NULL CHECK (position BETWEEN 0 AND 19),
    name            VARCHAR(200)   NOT NULL,
    price_amount    NUMERIC(12, 2),
    price_currency  VARCHAR(3),
    product_url     VARCHAR(500)   NOT NULL,
    image_key       VARCHAR(300),
    image_purged_at TIMESTAMP,
    created_at      TIMESTAMP      NOT NULL,
    updated_at      TIMESTAMP      NOT NULL,
    deleted_at      TIMESTAMP,
    CONSTRAINT chk_shopping_items_price CHECK (price_amount IS NULL OR price_amount > 0),
    CONSTRAINT chk_shopping_items_price_pair CHECK ((price_amount IS NULL) = (price_currency IS NULL))
);

-- Lecture des articles d'une demande (fiche, discussion de prix) : seuls les vivants.
CREATE INDEX idx_shopping_items_bid ON shopping_parcel_items (bid_id) WHERE deleted_at IS NULL;

-- Purge des photos : seules les lignes qui portent encore une image non purgée.
CREATE INDEX idx_shopping_items_live_image ON shopping_parcel_items (bid_id)
    WHERE image_key IS NOT NULL AND image_purged_at IS NULL;
