-- Solde gagné à la roue de récompenses : crédit non remboursable, comme REFERRAL_REWARD. Jamais négatif.
ALTER TABLE wallet_transactions DROP CONSTRAINT IF EXISTS wallet_transactions_type_check;
ALTER TABLE wallet_transactions ADD CONSTRAINT wallet_transactions_type_check CHECK (
    type IN ('TOP_UP','BID_PAYMENT','COMMISSION_DEDUCTED','REFUND','REFERRAL_REWARD',
             'ADMIN_REFUND_OUT','SELF_REFUND_OUT','FORFEITED_ON_DELETION',
             'ADMIN_CREDIT','ADMIN_DEBIT','TOP_UP_CODE','SUPPLEMENT_COMMISSION_DEDUCTED',
             'AMENDMENT_COMMISSION_DEDUCTED','TOPUP_DISPUTED','TOPUP_DISPUTE_REVERSED','WHEEL_REWARD')
);
ALTER TABLE wallet_transactions DROP CONSTRAINT IF EXISTS chk_wallet_tx_sign_matches_type;
ALTER TABLE wallet_transactions ADD CONSTRAINT chk_wallet_tx_sign_matches_type CHECK (
    NOT (type IN ('TOP_UP', 'REFUND', 'REFERRAL_REWARD', 'ADMIN_CREDIT', 'TOP_UP_CODE',
                  'TOPUP_DISPUTE_REVERSED', 'WHEEL_REWARD') AND amount < 0)
    AND NOT (type IN ('BID_PAYMENT', 'COMMISSION_DEDUCTED', 'ADMIN_REFUND_OUT', 'SELF_REFUND_OUT',
                      'FORFEITED_ON_DELETION', 'ADMIN_DEBIT', 'SUPPLEMENT_COMMISSION_DEDUCTED',
                      'AMENDMENT_COMMISSION_DEDUCTED', 'TOPUP_DISPUTED') AND amount > 0)
);

-- Dépense du mois en solde, relue à chaque tour de roue en or.
CREATE INDEX idx_reward_grants_wallet_month ON reward_grants(obtained_at) WHERE type = 'WALLET';
