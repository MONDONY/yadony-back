package com.yadony.api.signalements.events;

import com.yadony.api.signalements.ReportReason;

import java.util.UUID;

/**
 * Un problème a été signalé sur un colis, au guichet d'un magasin (spec §9). Publié dans la transaction du signalement ;
 * la société et l'expéditeur sont prévenus après le commit. Des identifiants et le numéro de suivi du colis (repris
 * dans le texte) : ni téléphone ni nom.
 *
 * @param reportId   le signalement créé
 * @param bidId      le colis
 * @param trackingNumber son numéro de suivi, lu dans la transaction du signalement ({@code null} : personne n'est
 *                   prévenu)
 * @param companyId  le créateur du trajet (la société)
 * @param senderId   l'expéditeur du colis
 * @param reporterId la personne qui signale (magasinier, société ou porteur), jamais prévenue de son propre geste
 * @param reason     un des quatre motifs du guichet
 */
public record StoreParcelIssueReportedEvent(UUID reportId, UUID bidId, String trackingNumber, UUID companyId,
                                            UUID senderId, UUID reporterId, ReportReason reason) {}
