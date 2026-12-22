-- promo_codes.discount_kind : nouveau sens COMMISSION_PERCENT, rate est la part de la commission
-- Yadony offerte (1.00 = commission nulle, sans frais minimum). Codes existants inchangés.
ALTER TABLE promo_codes
    DROP CONSTRAINT promo_codes_discount_kind_check,
    ADD CONSTRAINT promo_codes_discount_kind_check
        CHECK (discount_kind IN ('COMMISSION_POINTS', 'PRICE_PERCENT', 'COMMISSION_PERCENT'));

-- rate = 1 (100 %) n'est permis que pour COMMISSION_PERCENT : la remise est alors plafonnée à la
-- commission, le net du voyageur reste entier. Les deux autres sens restent strictement < 1.
-- La contrainte de V119 était anonyme : PostgreSQL l'a nommée promo_codes_rate_check.
ALTER TABLE promo_codes
    DROP CONSTRAINT promo_codes_rate_check,
    ADD CONSTRAINT promo_codes_rate_range_check
        CHECK (rate >= 0 AND (rate < 1 OR (rate = 1 AND discount_kind = 'COMMISSION_PERCENT')));
