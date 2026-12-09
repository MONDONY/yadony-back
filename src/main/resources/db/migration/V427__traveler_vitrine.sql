-- Vitrine du GP Pro (lot B du profil voyageur pro) : affiche de couverture vérifiée par l'équipe et phrase d'accroche.
--
-- traveler_posters : une ligne par affiche envoyée. L'image est gardée entière ; focal_y (0 = haut, 1 = bas) dit
-- quelle bande montrer dans le bandeau du profil. Cycle : PENDING (en vérification) puis APPROVED (en ligne) ou
-- REJECTED (avec un motif). Une nouvelle affiche en attente remplace la précédente (REPLACED) ; une affiche validée
-- remplace l'ancienne en ligne (REPLACED). L'ancienne en ligne reste affichée tant que la nouvelle n'est pas validée.
CREATE TABLE traveler_posters (
    id             UUID PRIMARY KEY,
    user_id        UUID          NOT NULL REFERENCES users (id),
    storage_key    VARCHAR(500)  NOT NULL,
    focal_y        NUMERIC(4, 3) NOT NULL DEFAULT 0.5,
    status         VARCHAR(16)   NOT NULL,
    reject_reason  VARCHAR(24),
    reviewed_by    UUID,
    reviewed_at    TIMESTAMP,
    created_at     TIMESTAMP     NOT NULL,
    updated_at     TIMESTAMP     NOT NULL,
    deleted_at     TIMESTAMP,
    CONSTRAINT chk_traveler_posters_focal_y CHECK (focal_y >= 0 AND focal_y <= 1),
    CONSTRAINT chk_traveler_posters_status CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'REPLACED')),
    CONSTRAINT chk_traveler_posters_reject_reason CHECK (reject_reason IS NULL
        OR reject_reason IN ('PHONE_NUMBER', 'LINK', 'INAPPROPRIATE', 'BLURRY', 'OTHER'))
);

-- Une seule affiche en attente et une seule en ligne par utilisateur (lignes vivantes).
CREATE UNIQUE INDEX uq_traveler_posters_pending
    ON traveler_posters (user_id) WHERE status = 'PENDING' AND deleted_at IS NULL;
CREATE UNIQUE INDEX uq_traveler_posters_approved
    ON traveler_posters (user_id) WHERE status = 'APPROVED' AND deleted_at IS NULL;

CREATE INDEX idx_traveler_posters_user ON traveler_posters (user_id);
-- File de vérification de l'équipe : les affiches en attente, les plus anciennes d'abord.
CREATE INDEX idx_traveler_posters_status_created ON traveler_posters (status, created_at);

-- Phrase d'accroche du GP Pro, 40 caractères au plus, ni numéro ni lien (contrôlée à l'enregistrement).
ALTER TABLE users ADD COLUMN tagline VARCHAR(40);
