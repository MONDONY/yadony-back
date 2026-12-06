-- Colis hors Yadony : l'anonymisation (rétention de 12 mois, ExternalParcelRetentionJob) efface la photo et le jeton
-- public chiffré en plus des noms et téléphones. Ces deux colonnes deviennent nullables ; l'empreinte du jeton
-- (public_token_hash, unique, non nulle) reste : la page /c/{jeton} répond 410 pour un colis anonymisé.
ALTER TABLE external_parcels ALTER COLUMN photo_key DROP NOT NULL;
ALTER TABLE external_parcels ALTER COLUMN public_token_enc DROP NOT NULL;
