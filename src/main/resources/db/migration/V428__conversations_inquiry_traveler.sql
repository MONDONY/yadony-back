-- Question avant réservation adressée à un voyageur GP Pro, sans trajet (lot C, vitrine GP Pro).
--
-- Une conversation INQUIRY peut désormais naître sans annonce : elle est rattachée au voyageur
-- (traveler_id) et non plus à un trajet. Elle reçoit son annonce quand l'expéditeur crée une
-- demande sur l'un des trajets de ce voyageur (promotion), et sort alors de l'index ci-dessous.
ALTER TABLE conversations DROP CONSTRAINT chk_conversations_inquiry_refs;
ALTER TABLE conversations
    ADD CONSTRAINT chk_conversations_inquiry_refs
    CHECK (kind <> 'INQUIRY' OR asker_id IS NOT NULL);

-- Une seule question sans trajet ouverte par couple (demandeur, voyageur). Les questions sur un
-- trajet restent tenues par conversations_inquiry_active_idx (asker_id, announcement_id).
CREATE UNIQUE INDEX conversations_inquiry_traveler_active_idx
    ON conversations (asker_id, traveler_id)
    WHERE kind = 'INQUIRY' AND announcement_id IS NULL
      AND deleted_at IS NULL AND closed_at IS NULL;
