-- Réglages des récompenses de parrainage, modifiables depuis l'admin sans redéploiement. Une seule ligne
-- (id = 1), jamais supprimée : pas de deleted_at. La devise du solde est toujours l'euro, sans colonne.
--
-- fee_discount_enabled vaut pour les DEUX codes (parrain et filleul) : vrai = remise sur les frais Yadony
-- (COMMISSION_PERCENT, jusqu'à 100 %), faux = remise en pourcentage du prix (PRICE_PERCENT, 20 % au plus,
-- borne vérifiée par le service car elle dépend du drapeau saisi dans la même requête).
-- monthly_budget_eur NULL = pas de budget mensuel. updated_by : id de l'admin, sans clé étrangère.
--
-- Ligne initiale = les valeurs de ReferralConfig (yadony.referral.*) : au déploiement rien ne change.
CREATE TABLE reward_settings (
    id                    SMALLINT      PRIMARY KEY CHECK (id = 1),
    wallet_amount         NUMERIC(8,2)  NOT NULL CHECK (wallet_amount >= 0.50 AND wallet_amount <= 50),
    discount_percent      INTEGER       NOT NULL CHECK (discount_percent BETWEEN 1 AND 100),
    welcome_percent       INTEGER       NOT NULL CHECK (welcome_percent BETWEEN 1 AND 100),
    code_validity_months  INTEGER       NOT NULL CHECK (code_validity_months BETWEEN 1 AND 24),
    max_rewarded_referees INTEGER       NOT NULL CHECK (max_rewarded_referees BETWEEN 1 AND 500),
    fee_discount_enabled  BOOLEAN       NOT NULL DEFAULT FALSE,
    monthly_budget_eur    NUMERIC(10,2) CHECK (monthly_budget_eur IS NULL OR monthly_budget_eur > 0),
    budget_alert_percent  INTEGER       NOT NULL CHECK (budget_alert_percent BETWEEN 1 AND 100),
    updated_by            UUID,
    updated_at            TIMESTAMP     NOT NULL DEFAULT (now() AT TIME ZONE 'UTC'),
    CHECK (fee_discount_enabled OR (discount_percent <= 20 AND welcome_percent <= 20))
);

INSERT INTO reward_settings (id, wallet_amount, discount_percent, welcome_percent, code_validity_months,
                             max_rewarded_referees, fee_discount_enabled, monthly_budget_eur, budget_alert_percent)
VALUES (1, 5.00, 5, 5, 6, 50, FALSE, NULL, 80);

-- Conditions FIGÉES sur l'invitation au moment où la récompense devient disponible : le parrain reçoit ce
-- qui lui a été promis, même si l'admin change les réglages avant son choix. Nulles tant que la récompense
-- n'est pas disponible. Une récompense AVAILABLE écrite par l'ancienne version de l'application (déploiement
-- en continu) les a nulles aussi : le code retombe alors sur les valeurs historiques.
ALTER TABLE referral_invitations
    ADD COLUMN reward_wallet_amount    NUMERIC(8,2),
    ADD COLUMN reward_discount_kind    VARCHAR(20),
    ADD COLUMN reward_discount_percent INTEGER,
    ADD COLUMN reward_validity_months  INTEGER;

-- Bornes simples des conditions figées (NULL permis : avant le déblocage, ou écrites par l'ancienne version).
ALTER TABLE referral_invitations
    ADD CONSTRAINT referral_invitations_reward_discount_kind_check
        CHECK (reward_discount_kind IN ('COMMISSION_POINTS', 'PRICE_PERCENT', 'COMMISSION_PERCENT')),
    ADD CONSTRAINT referral_invitations_reward_discount_percent_check
        CHECK (reward_discount_percent BETWEEN 1 AND 100),
    ADD CONSTRAINT referral_invitations_reward_wallet_amount_check
        CHECK (reward_wallet_amount > 0),
    ADD CONSTRAINT referral_invitations_reward_validity_months_check
        CHECK (reward_validity_months BETWEEN 1 AND 24);

-- Les récompenses déjà disponibles et pas encore choisies gardent la promesse d'avant : 5,00 EUR ou 5 % du prix, 6 mois.
UPDATE referral_invitations
   SET reward_wallet_amount    = 5.00,
       reward_discount_kind    = 'PRICE_PERCENT',
       reward_discount_percent = 5,
       reward_validity_months  = 6
 WHERE reward_status = 'AVAILABLE';

-- CAPPED : premier envoi du filleul livré, mais le parrain avait déjà atteint son plafond de filleuls
-- récompensés. Aucune récompense, aucun choix (la contrainte de cohérence de V321 reste vraie : reward_choice NULL).
ALTER TABLE referral_invitations DROP CONSTRAINT referral_invitations_reward_status_check;
ALTER TABLE referral_invitations
    ADD CONSTRAINT referral_invitations_reward_status_check
        CHECK (reward_status IN ('NONE', 'AVAILABLE', 'CHOSEN', 'CAPPED'));
