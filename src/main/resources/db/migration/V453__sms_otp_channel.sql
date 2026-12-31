-- Codes de connexion par WhatsApp : canal du code, et sort du message annoncé par Meta.
-- Les lignes existantes sont toutes des SMS. V452 est réservée par la PR 905 (colis d'une ville voisine).
ALTER TABLE sms_otp_tokens ADD COLUMN channel VARCHAR(10) NOT NULL DEFAULT 'SMS';
ALTER TABLE sms_otp_tokens ADD COLUMN provider_message_id VARCHAR(128);
ALTER TABLE sms_otp_tokens ADD COLUMN delivery_status VARCHAR(10);
ALTER TABLE sms_otp_tokens ADD COLUMN delivery_error_code INTEGER;

CREATE INDEX idx_sms_otp_provider_message ON sms_otp_tokens (provider_message_id);
