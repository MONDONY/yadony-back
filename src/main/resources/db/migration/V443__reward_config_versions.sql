-- Réglages versionnés de la roue de récompenses (roues normale et en or, objectifs, sources, pays, affichage).
-- Une ligne par version d'une section, jamais modifiée ni supprimée (trigger) : la dernière version est celle
-- en vigueur, les précédentes restent lisibles pour retrouver les règles d'un tirage ancien.
-- config = {"value": <la section>} : l'enveloppe permet de ranger aussi les sections qui sont des tableaux.
-- Aucune ligne = valeurs par défaut du code, roues éteintes : rien ne change au déploiement.
-- created_by : id de l'admin, sans clé étrangère.
CREATE TABLE reward_config_versions (
    id         UUID        PRIMARY KEY,
    section    VARCHAR(20) NOT NULL
        CHECK (section IN ('normal', 'gold', 'objectives', 'gold-sources', 'countries', 'display')),
    version    INTEGER     NOT NULL CHECK (version >= 1),
    config     JSONB       NOT NULL,
    created_by UUID,
    created_at TIMESTAMP   NOT NULL DEFAULT (now() AT TIME ZONE 'UTC'),
    CONSTRAINT uq_reward_config_versions_section_version UNIQUE (section, version)
);

CREATE OR REPLACE FUNCTION prevent_reward_config_versions_modification()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'Les versions de réglage de la roue sont immuables : opération % interdite', TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER reward_config_versions_immutable
    BEFORE UPDATE OR DELETE ON reward_config_versions
    FOR EACH ROW EXECUTE FUNCTION prevent_reward_config_versions_modification();
