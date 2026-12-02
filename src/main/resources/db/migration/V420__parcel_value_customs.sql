-- Valeur estimée du colis et signature du risque de saisie douanière, sur l'offre (bids) et la demande de colis
-- (package_requests). Additive : NULL pour les lignes existantes.
-- parcel_value_amount / parcel_value_currency : valeur saisie par l'expéditeur dans sa devise ;
-- parcel_value_eur : équivalent en euros au moment de la saisie ;
-- customs_risk_acknowledged_at : horodatage de la reconnaissance du risque de saisie par la douane.
ALTER TABLE bids ADD COLUMN IF NOT EXISTS parcel_value_amount NUMERIC(14,2);
ALTER TABLE bids ADD COLUMN IF NOT EXISTS parcel_value_currency VARCHAR(3);
ALTER TABLE bids ADD COLUMN IF NOT EXISTS parcel_value_eur NUMERIC(14,4);
ALTER TABLE bids ADD COLUMN IF NOT EXISTS customs_risk_acknowledged_at TIMESTAMP;

ALTER TABLE package_requests ADD COLUMN IF NOT EXISTS parcel_value_amount NUMERIC(14,2);
ALTER TABLE package_requests ADD COLUMN IF NOT EXISTS parcel_value_currency VARCHAR(3);
ALTER TABLE package_requests ADD COLUMN IF NOT EXISTS parcel_value_eur NUMERIC(14,4);
ALTER TABLE package_requests ADD COLUMN IF NOT EXISTS customs_risk_acknowledged_at TIMESTAMP;
