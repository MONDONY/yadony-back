-- Société : le numéro d'entreprise devient facultatif. PROFESSIONAL exige la raison sociale et le pays,
-- le numéro est libre. INDIVIDUAL ou non déclaré : les trois champs restent nuls (V368 inchangée).
ALTER TABLE users DROP CONSTRAINT IF EXISTS chk_users_traveler_status_pro_fields;
ALTER TABLE users
    ADD CONSTRAINT chk_users_traveler_status_pro_fields CHECK (
        (traveler_status IS NOT DISTINCT FROM 'PROFESSIONAL'
            AND business_name IS NOT NULL
            AND business_country IS NOT NULL)
        OR
        ((traveler_status IS NULL OR traveler_status = 'INDIVIDUAL')
            AND business_name IS NULL
            AND business_registration_number IS NULL
            AND business_country IS NULL)
    ) NOT VALID;
ALTER TABLE users VALIDATE CONSTRAINT chk_users_traveler_status_pro_fields;
