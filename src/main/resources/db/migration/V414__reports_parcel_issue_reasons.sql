-- V414 : problèmes signalés au guichet d'un magasin (spec magasins-magasiniers §9).
--
-- Quatre nouveaux motifs de signalement, cible BID : colis abîmé, ouvert, mauvais colis, manquant. Le CHECK
-- chk_reports_reason (V263) énumère le catalogue : il faut l'étendre, sans toucher aux motifs existants.

ALTER TABLE reports DROP CONSTRAINT IF EXISTS chk_reports_reason;
ALTER TABLE reports
    ADD CONSTRAINT chk_reports_reason CHECK (reason IN (
        'HARASSMENT', 'FAKE_PROFILE', 'SCAM_ATTEMPT', 'PROHIBITED_ITEM', 'FALSE_INFORMATION',
        'INAPPROPRIATE_CONTENT', 'SPAM', 'PAYMENT_ISSUE', 'APP_BUG', 'SCREEN_BUG', 'OTHER',
        'PARCEL_DAMAGED', 'PARCEL_OPENED', 'WRONG_PARCEL', 'PARCEL_MISSING'));
