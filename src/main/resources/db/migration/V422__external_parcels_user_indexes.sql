-- Colis hors Yadony : « Mes colis » lit les colis d'un compte par sender_user_id ou recipient_user_id (rattachement
-- par téléphone de confiance ou par « Ajouter à mes colis »). Index partiels : les lignes supprimées en douceur et
-- les colis sans compte rattaché (la grande majorité) n'y figurent pas.
CREATE INDEX idx_external_parcels_sender_user
    ON external_parcels (sender_user_id) WHERE sender_user_id IS NOT NULL AND deleted_at IS NULL;
CREATE INDEX idx_external_parcels_recipient_user
    ON external_parcels (recipient_user_id) WHERE recipient_user_id IS NOT NULL AND deleted_at IS NULL;
