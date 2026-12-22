-- promo_codes.discount_kind : nouveau sens COMMISSION_PERCENT, rate est la part de la commission
-- Yadony offerte (1.00 = commission nulle, sans frais minimum). Codes existants inchangés.
ALTER TABLE promo_codes
    DROP CONSTRAINT promo_codes_discount_kind_check,
    ADD CONSTRAINT promo_codes_discount_kind_check
        CHECK (discount_kind IN ('COMMISSION_POINTS', 'PRICE_PERCENT', 'COMMISSION_PERCENT'));
