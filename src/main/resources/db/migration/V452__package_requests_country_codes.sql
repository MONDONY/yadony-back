-- V452 : pays ISO-2 des deux villes d'une demande de colis, tels que l'expéditeur les a choisis.
--
-- La demande ne gardait que le nom des villes ; le pays se déduisait de la ville la plus peuplée portant ce nom.
-- C'est faux pour les homonymes : Saint-Denis donnait La Réunion, Orléans le Canada, Kita le Japon. Un trajet
-- « proche » (une ville identique, l'autre dans le même pays) passait donc inaperçu, ou à tort.
--
-- NULL = inconnu (demande d'avant, ancienne application) : le pays reste déduit du nom, à la lecture. Pas de
-- rattrapage : écrire une déduction la ferait passer pour un choix.

ALTER TABLE package_requests ADD COLUMN IF NOT EXISTS departure_country_code VARCHAR(2);
ALTER TABLE package_requests ADD COLUMN IF NOT EXISTS arrival_country_code VARCHAR(2);
