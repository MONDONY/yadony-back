package com.yadony.api.vitrine;

/** Cycle d'une affiche : en vérification, en ligne, refusée, ou remplacée par une plus récente. */
public enum VitrinePosterStatus {
    PENDING, APPROVED, REJECTED, REPLACED
}
