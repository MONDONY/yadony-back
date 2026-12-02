-- Société et porteurs : porteur facultatif d'un trajet de société. traveler_id reste le créateur, celui qui
-- négocie et touche l'argent ; carrier_id est le membre de son équipe qui voyage et scanne les colis. NULL :
-- pas de porteur (trajet ordinaire, ou la société est elle-même le voyageur). Additive : aucun trajet
-- existant n'a de porteur.
ALTER TABLE announcements ADD COLUMN carrier_id UUID REFERENCES users(id);

-- Relances « associez un porteur » déjà envoyées à la société (0 : aucune), tenu par le rappel planifié.
ALTER TABLE announcements ADD COLUMN carrier_reminder_stage SMALLINT NOT NULL DEFAULT 0;

-- « Mes trajets assignés », détachement d'un membre et plafond hebdomadaire lisent les trajets d'un porteur.
CREATE INDEX idx_announcements_carrier ON announcements (carrier_id) WHERE carrier_id IS NOT NULL;
