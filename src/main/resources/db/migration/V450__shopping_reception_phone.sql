-- Achat en ligne : numéro que le livreur du marchand appelle, choisi par le voyageur avec son adresse de réception.
-- Facultatif, au format international (« + » et 15 chiffres au plus). Ce n'est pas le numéro de son compte, qui ne sort
-- jamais d'ici : c'est celui qu'il décide de partager pour cette livraison. Il suit l'adresse : montré et effacé avec elle.
ALTER TABLE shopping_parcels ADD COLUMN reception_phone VARCHAR(16);
-- Réglage « Je reçois des achats en ligne » du trajet : le même numéro, pour ne pas le ressaisir à chaque demande.
ALTER TABLE announcements ADD COLUMN shopping_phone VARCHAR(16);
