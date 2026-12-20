-- Colis mobile money acceptés : plus d'échéance de paiement de 30 minutes. L'expéditeur paie
-- quand il veut ; le colis ne se ferme qu'à la date limite de remise du trajet ou par une
-- annulation avant paiement. Les colis déjà acceptés et encore dans leur fenêtre au moment du
-- déploiement suivent la même règle : leur échéance future est retirée. Une échéance déjà
-- passée (fermeture à la date limite de remise, dépôt encore ouvert chez l'opérateur) est
-- laissée telle quelle, l'expiration existante la traite.
UPDATE bids
SET awaiting_payment_expires_at = NULL
WHERE status = 'AWAITING_PAYMENT'
  AND payment_method = 'MOBILE_MONEY'
  AND awaiting_payment_expires_at > (now() AT TIME ZONE 'UTC');
