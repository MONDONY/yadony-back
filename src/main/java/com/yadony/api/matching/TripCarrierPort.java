package com.yadony.api.matching;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.company.dto.CarrierView;

import java.util.UUID;

/**
 * Porteur d'un trajet de société, vu depuis {@code matching/} : l'affectation demandée à la création et ce que
 * montrent la fiche et la recherche. Implémenté dans {@code company/} ({@code CarrierAssignmentService}), même
 * découpage que {@link BidAmendmentSummaryPort}.
 */
public interface TripCarrierPort {

    /** Aucun porteur (port absent, tests unitaires) : la création ignore la demande, les réponses restent nues. */
    TripCarrierPort NONE = new TripCarrierPort() {
        @Override
        public void assignOnCreate(AnnouncementEntity created, UUID carrierId) {
        }

        @Override
        public void assertCarrierCanTake(AnnouncementEntity trip, java.time.LocalDate departureDate) {
        }

        @Override
        public TripCarrier describe(AnnouncementEntity announcement, UserEntity creator, UserEntity carrier) {
            return null;
        }

        @Override
        public boolean carrierUiEnabled() {
            return false;
        }
    };

    /**
     * Drapeau {@code yadony.company.carrier-ui.enabled} : tant que l'app n'a pas les écrans du porteur, le porteur
     * n'agit pas sur le trajet hors des scans (« mark-arrived » reste au créateur seul, comme avant).
     */
    boolean carrierUiEnabled();

    /**
     * Associe le porteur demandé au trajet tout juste créé, dans la transaction de création : un refus (RFC 7807)
     * annule la création. {@code carrierId} nul : rien.
     */
    void assignOnCreate(AnnouncementEntity created, UUID carrierId);

    /**
     * Le porteur du trajet y prend une place dans la semaine de {@code departureDate} (plafond hebdomadaire) :
     * publication d'un brouillon jamais publié qui a déjà un porteur (sa date actuelle), ou trajet déjà publié dont
     * le départ change de semaine (la nouvelle date, avant toute écriture). Dans la transaction appelante ; un refus
     * (RFC 7807, 403 {@code weekly-limit-reached}) laisse le trajet tel quel. Sans porteur : rien.
     */
    void assertCarrierCanTake(AnnouncementEntity trip, java.time.LocalDate departureDate);

    /**
     * Porteur et état à montrer pour ce trajet ; {@code null} pour un trajet ordinaire (créateur qui n'est pas
     * une société, sans porteur), dont la réponse ne change pas.
     *
     * @param creator le créateur ({@code travelerId}), déjà chargé par l'appelant
     * @param carrier le porteur ({@code carrierId}), déjà chargé, ou {@code null}
     */
    TripCarrier describe(AnnouncementEntity announcement, UserEntity creator, UserEntity carrier);

    /** {@code state} : {@code ASSIGNED}, {@code PENDING} ou {@code COMPANY_FALLBACK} ; {@code carrier} nul sans porteur. */
    record TripCarrier(CarrierView carrier, String state) {}
}
