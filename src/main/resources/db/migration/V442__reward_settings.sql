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
