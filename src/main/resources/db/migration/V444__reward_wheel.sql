-- Roue de récompenses : séries de chances, tours joués, gains. Dates en UTC sans fuseau, comme promo_codes.
--
-- Série : un lot de chances. source = d'où il vient (COOLDOWN = série normale rouverte après l'attente, sinon
-- l'objectif ou la livraison) ; reference = ce qui l'a fait naître (série précédente, colis, trajet). L'unicité
-- (compte, roue, source, reference) garantit qu'un événement rejoué ne donne jamais deux fois des chances.
-- chances_total, available_at et expires_at sont figés à la création : changer un réglage ne touche ni une
-- série donnée, ni une attente commencée.
CREATE TABLE reward_wheel_series (
    id            UUID         PRIMARY KEY,
    user_id       UUID         NOT NULL REFERENCES users(id),
    wheel         VARCHAR(10)  NOT NULL CHECK (wheel IN ('NORMAL', 'GOLD')),
    source        VARCHAR(30)  NOT NULL
        CHECK (source IN ('COOLDOWN', 'ACCOUNT_COMPLETED', 'PAYMENT_METHOD_ADDED', 'PARCEL_SENT',
                          'TRIP_FIRST_PARCEL', 'PARCEL_DELIVERED', 'REFEREE_DELIVERED')),
    reference     VARCHAR(100) NOT NULL,
    audience      VARCHAR(10)  NOT NULL CHECK (audience IN ('ALL', 'SENDER', 'TRAVELER')),
    chances_total INTEGER      NOT NULL CHECK (chances_total >= 1),
    chances_left  INTEGER      NOT NULL CHECK (chances_left >= 0),
    status        VARCHAR(10)  NOT NULL
        CHECK (status IN ('ACTIVE', 'WON', 'LOST', 'EXPIRED', 'CANCELLED', 'SUSPENDED')),
    available_at  TIMESTAMP    NOT NULL,
    expires_at    TIMESTAMP    NOT NULL,
    suspended_at  TIMESTAMP,
    ended_at      TIMESTAMP,
    created_at    TIMESTAMP    NOT NULL,
    CONSTRAINT uq_reward_wheel_series_origin UNIQUE (user_id, wheel, source, reference),
    CHECK (chances_left <= chances_total),
    CHECK ((status = 'SUSPENDED') = (suspended_at IS NOT NULL)),
    CHECK ((status IN ('ACTIVE', 'SUSPENDED')) = (ended_at IS NULL))
);
CREATE INDEX idx_reward_wheel_series_open ON reward_wheel_series(user_id, wheel)
    WHERE status IN ('ACTIVE', 'SUSPENDED');
CREATE INDEX idx_reward_wheel_series_reference ON reward_wheel_series(source, reference);

-- Tour : un tirage. prize = le lot tel qu'il était réglé au moment du tirage (nul si perdu) ;
-- config_version = version du réglage de la roue (nulle : valeurs par défaut du code) ;
-- response = la réponse rendue, resservie telle quelle si l'app renvoie la même clé.
CREATE TABLE reward_wheel_spins (
    id              UUID        PRIMARY KEY,
    user_id         UUID        NOT NULL REFERENCES users(id),
    series_id       UUID        NOT NULL REFERENCES reward_wheel_series(id),
    wheel           VARCHAR(10) NOT NULL CHECK (wheel IN ('NORMAL', 'GOLD')),
    idempotency_key UUID        NOT NULL,
    config_version  UUID        REFERENCES reward_config_versions(id),
    won             BOOLEAN     NOT NULL,
    prize           JSONB,
    segment_index   INTEGER     NOT NULL CHECK (segment_index BETWEEN 0 AND 9),
    response        TEXT,
    played_at       TIMESTAMP   NOT NULL,
    CONSTRAINT uq_reward_wheel_spins_key UNIQUE (user_id, idempotency_key),
    CHECK (won = (prize IS NOT NULL))
);
CREATE INDEX idx_reward_wheel_spins_series ON reward_wheel_spins(series_id);
CREATE INDEX idx_reward_wheel_spins_wins ON reward_wheel_spins(user_id, wheel, played_at) WHERE won;

-- Gain : ce que le compte a reçu. source = roue, reference = le tour : un tour ne paie qu'une fois.
CREATE TABLE reward_grants (
    id            UUID         PRIMARY KEY,
    user_id       UUID         NOT NULL REFERENCES users(id),
    source        VARCHAR(30)  NOT NULL CHECK (source IN ('WHEEL', 'WHEEL_GOLD')),
    reference     VARCHAR(100) NOT NULL,
    type          VARCHAR(20)  NOT NULL CHECK (type IN ('FEE_CODE', 'WALLET')),
    fee_percent   INTEGER      CHECK (fee_percent BETWEEN 1 AND 100),
    promo_code_id UUID         UNIQUE REFERENCES promo_codes(id),
    amount        NUMERIC(8,2) CHECK (amount > 0),
    currency      VARCHAR(3),
    prize         JSONB        NOT NULL,
    obtained_at   TIMESTAMP    NOT NULL,
    expires_at    TIMESTAMP,
    CONSTRAINT uq_reward_grants_reference UNIQUE (source, reference),
    CHECK ((type = 'FEE_CODE') = (promo_code_id IS NOT NULL AND fee_percent IS NOT NULL)),
    CHECK ((type = 'WALLET') = (amount IS NOT NULL AND currency IS NOT NULL))
);
CREATE INDEX idx_reward_grants_user ON reward_grants(user_id);

-- Majorité déclarée par un compte sans date de naissance : première déclaration gardée, jamais modifiée.
CREATE TABLE reward_wheel_age_confirmations (
    user_id      UUID      PRIMARY KEY REFERENCES users(id),
    confirmed_at TIMESTAMP NOT NULL
);

-- Codes gagnés à la roue, normale ou en or.
ALTER TABLE promo_codes DROP CONSTRAINT promo_codes_origin_check;
ALTER TABLE promo_codes
    ADD CONSTRAINT promo_codes_origin_check
        CHECK (origin IN ('ADMIN', 'REFERRAL_REWARD', 'REFERRAL_WELCOME', 'WHEEL', 'WHEEL_GOLD'));
