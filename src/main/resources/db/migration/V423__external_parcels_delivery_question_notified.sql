-- Colis hors Yadony : instant du dernier push « Avez-vous livré le colis de X ? » envoyé à l'équipe du trajet.
-- La tâche planifiée n'interroge que les colis arrivés dont l'échéance (delivery_question_due_at) est passée et
-- dont ce push date d'avant cette échéance (ou n'a jamais été envoyé) : un seul push par échéance, même si la tâche
-- repasse. « Pas encore » repousse l'échéance, donc rouvre une relance.
ALTER TABLE external_parcels ADD COLUMN delivery_question_notified_at TIMESTAMP;
