-- Litiges des déclarations de remise et de livraison (recette du 01/12, M-1) : un nouveau démenti ou une nouvelle
-- escalade sur le même colis ouvre un litige NEUF. Le litige précédent, tranché par l'admin ou retiré par une partie,
-- reste tel quel (décision, note, date). UNIQUE (bid_id, type) de V174 l'interdisait : le second démenti rouvrait le
-- litige retiré, ou se rattachait en silence au litige déjà tranché, et l'admin ne voyait rien.
--
-- Les quatre types concernés gardent au plus UN litige non résolu par colis : l'ouverture reste idempotente et deux
-- ouvertures concurrentes ne créent jamais deux litiges ouverts. Tous les autres types gardent l'unicité de V174.
-- (SENDER_NO_SHOW_UNCONTESTED, ouvert une seule fois par déclaration d'absence, reste dans l'unicité stricte.)

ALTER TABLE disputes DROP CONSTRAINT uq_disputes_bid_id_type;

CREATE UNIQUE INDEX uq_disputes_bid_id_type
    ON disputes (bid_id, type)
    WHERE type NOT IN ('HANDOVER_DENIED', 'DELIVERY_DENIED_CONTESTED', 'HANDOVER_UNCONFIRMED', 'DELIVERY_UNCONFIRMED');

CREATE UNIQUE INDEX uq_disputes_declaration_open_per_bid_type
    ON disputes (bid_id, type)
    WHERE type IN ('HANDOVER_DENIED', 'DELIVERY_DENIED_CONTESTED', 'HANDOVER_UNCONFIRMED', 'DELIVERY_UNCONFIRMED')
      AND status <> 'RESOLVED'
      AND deleted_at IS NULL;
