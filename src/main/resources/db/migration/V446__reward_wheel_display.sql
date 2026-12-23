-- Rappel « roue prête » et suivi des fenêtres de la roue. Dates en UTC sans fuseau, comme V444.

-- Préférence du rappel. Nulle = éteint, le cas de tous les comptes. La date sert à ne pas rappeler une attente
-- déjà finie quand la personne active le rappel : elle vient de voir sa roue.
ALTER TABLE user_notification_preferences ADD COLUMN wheel_reminder_since TIMESTAMP;
CREATE INDEX idx_notification_prefs_wheel_reminder ON user_notification_preferences(user_id)
    WHERE wheel_reminder_since IS NOT NULL;

-- Un rappel au plus par attente (série rouverte) : la ligne est écrite AVANT l'envoi, jamais retirée. Un envoi en
-- échec n'est donc pas repris, et deux instances ne peuvent pas prévenir deux fois.
CREATE TABLE reward_wheel_reminders (
    series_id  UUID      PRIMARY KEY REFERENCES reward_wheel_series(id),
    user_id    UUID      NOT NULL REFERENCES users(id),
    claimed_at TIMESTAMP NOT NULL
);
CREATE INDEX idx_reward_wheel_reminders_user ON reward_wheel_reminders(user_id);

-- Fenêtres montrées : un compteur par compte, jour de Paris, moment et action, jamais une ligne par appel. La
-- taille est ainsi bornée quel que soit le nombre d'appels. Purgée chaque nuit après 13 mois
-- (WheelDisplayPurgeScheduler), d'où l'index par jour.
CREATE TABLE reward_wheel_displays (
    user_id    UUID        NOT NULL REFERENCES users(id),
    paris_day  DATE        NOT NULL,
    moment     VARCHAR(30) NOT NULL
        CHECK (moment IN ('APP_OPEN', 'PARCEL_ACCEPTED', 'DELIVERY_CONFIRMED', 'KYC_VERIFIED', 'TRIP_PUBLISHED',
                          'REQUEST_PUBLISHED', 'SEARCH_NO_TRIP_RESULTS')),
    action     VARCHAR(10) NOT NULL CHECK (action IN ('SHOWN', 'PLAYED', 'LATER', 'CLOSED')),
    times      INTEGER     NOT NULL CHECK (times >= 1),
    PRIMARY KEY (user_id, paris_day, moment, action)
);
CREATE INDEX idx_reward_wheel_displays_day ON reward_wheel_displays(paris_day);

-- « Plus tard » de suite, et pause en cours. La fin de la pause est figée quand elle commence.
CREATE TABLE reward_wheel_display_states (
    user_id      UUID      PRIMARY KEY REFERENCES users(id),
    later_streak INTEGER   NOT NULL CHECK (later_streak >= 0),
    paused_until TIMESTAMP
);

-- Statistiques du mois.
CREATE INDEX idx_reward_wheel_spins_played ON reward_wheel_spins(played_at);
CREATE INDEX idx_reward_grants_obtained ON reward_grants(obtained_at);
