-- Notation après livraison : une demande d'avis par (noteur, noté, trajet).
-- Elle regroupe tous les colis de la même paire sur la même annonce, porte l'état (en attente, donné,
-- expiré), les dates de livraison, l'échéance à 14 jours et le suivi des rappels.

CREATE TABLE rating_requests (
    id                  UUID PRIMARY KEY,
    rater_id            UUID        NOT NULL REFERENCES users (id),
    rated_user_id       UUID        NOT NULL REFERENCES users (id),
    announcement_id     UUID        NOT NULL REFERENCES announcements (id),
    rater_role          VARCHAR(20) NOT NULL,
    status              VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    first_delivered_at  TIMESTAMPTZ NOT NULL,
    last_delivered_at   TIMESTAMPTZ NOT NULL,
    expires_at          TIMESTAMPTZ NOT NULL,
    reminder_count      SMALLINT    NOT NULL DEFAULT 0,
    last_reminder_at    TIMESTAMPTZ,
    on_hold             BOOLEAN     NOT NULL DEFAULT FALSE,
    rating_id           UUID REFERENCES ratings (id),
    created_at          TIMESTAMPTZ NOT NULL,
    updated_at          TIMESTAMPTZ NOT NULL,
    deleted_at          TIMESTAMPTZ,
    CONSTRAINT chk_rating_requests_status CHECK (status IN ('PENDING', 'DONE', 'EXPIRED')),
    CONSTRAINT chk_rating_requests_rater_role CHECK (rater_role IN ('SENDER', 'TRAVELER'))
);

-- Une seule demande par paire et par trajet.
CREATE UNIQUE INDEX uq_rating_requests_rater_rated_announcement
    ON rating_requests (rater_id, rated_user_id, announcement_id)
    WHERE deleted_at IS NULL;

-- Ordonnanceur : demandes échues et rappels à envoyer.
CREATE INDEX idx_rating_requests_status_expires ON rating_requests (status, expires_at);

-- File d'avis d'un utilisateur.
CREATE INDEX idx_rating_requests_rater_status ON rating_requests (rater_id, status)
    WHERE deleted_at IS NULL;

-- Colis couverts par une demande. Un colis figure dans DEUX demandes (expéditeur -> voyageur et
-- voyageur -> expéditeur) : l'unicité porte donc sur (request_id, bid_id), et un colis ne peut figurer
-- qu'une fois par sens puisque son expéditeur, son voyageur et son annonce sont uniques.
CREATE TABLE rating_request_bids (
    request_id UUID NOT NULL REFERENCES rating_requests (id),
    bid_id     UUID NOT NULL REFERENCES bids (id),
    PRIMARY KEY (request_id, bid_id)
);

-- Retrouver la demande d'un colis (findByBidIdAndRaterId).
CREATE INDEX idx_rating_request_bids_bid ON rating_request_bids (bid_id);

-- Avis : étiquettes, date de publication (note cachée tant que l'autre n'a pas noté) et demande d'origine.
ALTER TABLE ratings
    ADD COLUMN tags              TEXT[]      NOT NULL DEFAULT '{}',
    ADD COLUMN published_at      TIMESTAMPTZ,
    ADD COLUMN rating_request_id UUID REFERENCES rating_requests (id);

-- Remplissage 1 : les avis existants restent visibles tels quels.
UPDATE ratings SET published_at = created_at;

-- Remplissage 2 : une demande par sens pour chaque colis livré depuis moins de 14 jours, regroupée par
-- (noteur, noté, annonce) ; DONE (avec l'avis) si le noteur a déjà noté un des colis du groupe.
-- bids.delivered_at est un TIMESTAMP en UTC (V285) : on le convertit en TIMESTAMPTZ.
CREATE TEMP TABLE tmp_rating_request_src AS
WITH delivered AS (
    SELECT b.id AS bid_id,
           b.sender_id,
           a.traveler_id,
           b.announcement_id,
           b.delivered_at AT TIME ZONE 'UTC' AS delivered_at
    FROM bids b
             JOIN announcements a ON a.id = b.announcement_id
    WHERE b.status = 'COMPLETED'
      AND b.deleted_at IS NULL
      AND b.delivered_at IS NOT NULL
      AND b.delivered_at AT TIME ZONE 'UTC' >= now() - INTERVAL '14 days'
      AND b.sender_id <> a.traveler_id
),
     directions AS (
         SELECT bid_id, sender_id AS rater_id, traveler_id AS rated_user_id, announcement_id,
                delivered_at, 'SENDER' AS rater_role
         FROM delivered
         UNION ALL
         SELECT bid_id, traveler_id, sender_id, announcement_id, delivered_at, 'TRAVELER'
         FROM delivered
     )
SELECT d.bid_id, d.rater_id, d.rated_user_id, d.announcement_id, d.delivered_at, d.rater_role,
       r.id AS rating_id, r.created_at AS rating_created_at
FROM directions d
         LEFT JOIN ratings r
                   ON r.bid_id = d.bid_id AND r.rater_id = d.rater_id AND r.deleted_at IS NULL;

INSERT INTO rating_requests (id, rater_id, rated_user_id, announcement_id, rater_role, status,
                             first_delivered_at, last_delivered_at, expires_at, rating_id,
                             created_at, updated_at)
SELECT gen_random_uuid(),
       s.rater_id,
       s.rated_user_id,
       s.announcement_id,
       s.rater_role,
       CASE WHEN bool_or(s.rating_id IS NOT NULL) THEN 'DONE' ELSE 'PENDING' END,
       min(s.delivered_at),
       max(s.delivered_at),
       max(s.delivered_at) + INTERVAL '14 days',
       (array_agg(s.rating_id ORDER BY s.rating_created_at) FILTER (WHERE s.rating_id IS NOT NULL))[1],
       now(),
       now()
FROM tmp_rating_request_src s
GROUP BY s.rater_id, s.rated_user_id, s.announcement_id, s.rater_role;

INSERT INTO rating_request_bids (request_id, bid_id)
SELECT rr.id, s.bid_id
FROM tmp_rating_request_src s
         JOIN rating_requests rr
              ON rr.rater_id = s.rater_id
                  AND rr.rated_user_id = s.rated_user_id
                  AND rr.announcement_id = s.announcement_id
                  AND rr.deleted_at IS NULL;

DROP TABLE tmp_rating_request_src;

-- Remplissage 3 : la note qui a clos une demande DONE pointe vers elle.
UPDATE ratings r SET rating_request_id = rr.id FROM rating_requests rr WHERE rr.rating_id = r.id;

-- Une seule note par demande (créé après le remplissage, qui ne lie qu'une note par demande).
CREATE UNIQUE INDEX uq_ratings_rating_request
    ON ratings (rating_request_id)
    WHERE rating_request_id IS NOT NULL AND deleted_at IS NULL;
