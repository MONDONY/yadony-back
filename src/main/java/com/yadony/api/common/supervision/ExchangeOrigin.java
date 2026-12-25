package com.yadony.api.common.supervision;

/** D'où part un échange, tel que le serveur peut le savoir. */
public enum ExchangeOrigin {
    /** L'app, sans savoir si la personne agit comme expéditeur ou comme voyageur. */
    APP,
    SENDER_APP,
    TRAVELER_APP,
    /** Un navigateur : site, espace Pro ou console. */
    WEB,
    /** La plateforme elle-même (message automatique). */
    SERVER,
    STRIPE,
    MOBILE_MONEY,
    IDENTITY,
    /** Autre appelant (robot, outil). */
    OTHER
}
