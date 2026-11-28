package com.yadony.api.gppro;

/**
 * Ce que l'app affiche du justificatif de société ({@code GpProStatusResponse#companyProofState}).
 *
 * <ul>
 *   <li>{@code NONE} : société sans justificatif, rien déposé ; ses versements sont retenus.</li>
 *   <li>{@code PENDING} : dépôt en cours d'examen.</li>
 *   <li>{@code ACCEPTED} : justificatif accepté.</li>
 *   <li>{@code REFUSED} : dernier dépôt refusé, un nouveau dépôt est possible tout de suite.</li>
 *   <li>{@code NOT_REQUIRED} : pas une société, ou ancien GP Pro validé avec un numéro d'entreprise.</li>
 * </ul>
 */
public enum CompanyProofState {
    NONE, PENDING, ACCEPTED, REFUSED, NOT_REQUIRED
}
