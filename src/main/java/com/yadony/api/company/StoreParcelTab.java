package com.yadony.api.company;

/**
 * Onglets « Colis du magasin » (spec §8, écran 31). {@code TO_RECEIVE} : passages 1 et 3 à faire (colis acceptés
 * attendus au magasin de départ, colis remis ou en route attendus au magasin d'arrivée). {@code TO_DELIVER} : colis
 * arrivés au magasin d'arrivée, à remettre au destinataire (passage 4).
 */
public enum StoreParcelTab {
    TO_RECEIVE,
    TO_DELIVER
}
