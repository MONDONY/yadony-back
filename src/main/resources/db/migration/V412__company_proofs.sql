-- Justificatif de société avant le premier versement.
--
-- company_proofs : une demande par dépôt (PENDING -> ACCEPTED ou REFUSED). Au moins un numéro d'entreprise
-- ou un document (règle tenue par le service). Le numéro est chiffré au repos (AES-256-GCM, comme
-- users.business_registration_number) : jamais dans un WHERE, un journal, un audit ni un message. La
-- décision et le numéro sont conservés après la décision ; seuls les fichiers sont purgés. Une seule
-- demande en attente par société (index unique partiel) ; après un refus, un nouveau dépôt crée une
-- nouvelle ligne.
--
-- company_proof_reminders : marqueur des rappels, une ligne par société. Une société qui n'a jamais
-- rien déposé n'a aucune ligne dans company_proofs : le marqueur vit donc à part. last_reminder_at borne
-- la relance à une par semaine ; cash_reminder_sent_at marque le rappel unique après une livraison payée
-- en espèces.
--
-- gp_pro_documents : un document se rattache à une demande GP Pro OU à un justificatif de société,
-- jamais aux deux. Nouveau type COMPANY_PROOF.
--
-- payout_holds : nouveau motif COMPANY_PROOF_MISSING (contrainte de V270 recréée, V270 inchangée).

CREATE TABLE company_proofs (
    id                           UUID PRIMARY KEY,
    user_id                      UUID          NOT NULL REFERENCES users (id),
    business_registration_number VARCHAR(255),
    status                       VARCHAR(20)   NOT NULL,
    decided_by                   UUID,
    decided_at                   TIMESTAMP,
    decision_reason              VARCHAR(1000),
    created_at                   TIMESTAMP     NOT NULL,
    updated_at                   TIMESTAMP     NOT NULL,
    deleted_at                   TIMESTAMP,
    CONSTRAINT chk_company_proofs_status CHECK (status IN ('PENDING', 'ACCEPTED', 'REFUSED'))
);

CREATE INDEX idx_company_proofs_user ON company_proofs (user_id);
CREATE INDEX idx_company_proofs_status ON company_proofs (status, created_at) WHERE deleted_at IS NULL;
CREATE UNIQUE INDEX uq_company_proofs_pending
    ON company_proofs (user_id)
    WHERE status = 'PENDING' AND deleted_at IS NULL;

CREATE TABLE company_proof_reminders (
    id                    UUID PRIMARY KEY,
    user_id               UUID      NOT NULL REFERENCES users (id),
    last_reminder_at      TIMESTAMP,
    cash_reminder_sent_at TIMESTAMP,
    created_at            TIMESTAMP NOT NULL,
    updated_at            TIMESTAMP NOT NULL,
    deleted_at            TIMESTAMP
);

CREATE UNIQUE INDEX uq_company_proof_reminders_user
    ON company_proof_reminders (user_id)
    WHERE deleted_at IS NULL;

ALTER TABLE gp_pro_documents ADD COLUMN company_proof_id UUID REFERENCES company_proofs (id);
CREATE INDEX idx_gp_pro_documents_company_proof
    ON gp_pro_documents (company_proof_id)
    WHERE company_proof_id IS NOT NULL AND deleted_at IS NULL;
ALTER TABLE gp_pro_documents DROP CONSTRAINT gp_pro_documents_type_check;
ALTER TABLE gp_pro_documents ADD CONSTRAINT gp_pro_documents_type_check
    CHECK (doc_type IN ('BUSINESS_REGISTRATION', 'TRAVEL_PROOF', 'SOCIAL_PROFILE', 'OTHER', 'COMPANY_PROOF'));
ALTER TABLE gp_pro_documents ADD CONSTRAINT chk_gp_pro_documents_single_parent
    CHECK (application_id IS NULL OR company_proof_id IS NULL);

ALTER TABLE payout_holds DROP CONSTRAINT chk_payout_holds_reason;
ALTER TABLE payout_holds ADD CONSTRAINT chk_payout_holds_reason
    CHECK (reason IN ('BANNED', 'KYC_REVOKED', 'COMPANY_PROOF_MISSING'));

-- ── Rattrapage ───────────────────────────────────────────────────────────────────────────────
-- Sociétés déjà validées sans numéro d'entreprise (GP Pro avec raison sociale et pays, possible depuis V404) :
-- gelées comme le serait une nouvelle validation. Un ancien GP Pro validé avec un numéro n'est jamais gelé.
-- Le test IS NULL ne lit pas la valeur chiffrée : un numéro absent est NULL en base.
INSERT INTO payout_holds (user_id, reason, held_since)
SELECT u.id, 'COMPANY_PROOF_MISSING', NOW() AT TIME ZONE 'UTC'
FROM users u
WHERE u.gp_pro = TRUE
  AND u.deleted_at IS NULL
  AND NULLIF(BTRIM(u.business_name), '') IS NOT NULL
  AND NULLIF(BTRIM(u.business_country), '') IS NOT NULL
  AND u.business_registration_number IS NULL
ON CONFLICT DO NOTHING;
