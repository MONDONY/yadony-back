package com.yadony.api.shopping;

import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;

import java.util.EnumSet;
import java.util.Set;

/**
 * Règle unique du carton « orphelin » : un achat en ligne arrivé (ou resté) chez le voyageur alors que le colis ne
 * partira plus. La déclaration du voyageur ({@code ShoppingService#declareStrayArrival}), le bouton que lui montre la
 * vue ({@code ShoppingView#strayDeclarable}) et le signalement automatique à la fin du colis
 * ({@link ShoppingParcelClosure}) la lisent tous ici : ils ne peuvent pas diverger.
 */
final class ShoppingStrayRules {

    /** Statuts de l'offre où un carton chez le voyageur est orphelin : le colis ne partira plus. */
    static final Set<BidStatus> STRAY_STATUSES = EnumSet.of(BidStatus.CANCELLED, BidStatus.PARCEL_REFUSED);

    private ShoppingStrayRules() {
    }

    /**
     * Un carton peut-il être déclaré sur ce colis ? Achat en ligne, offre annulée ou refusée, et adresse déjà montrée à
     * l'expéditeur (offre acceptée et payée) : annulée en négociation, l'offre n'a jamais eu d'adresse où livrer.
     */
    static boolean declarationAllowed(BidEntity bid, ShoppingParcelEntity parcel) {
        return bid.getParcelKind() == ParcelKind.SHOPPING && STRAY_STATUSES.contains(bid.getStatus())
                && parcel.getAddressRevealedAt() != null;
    }

    /** Déclaration permise et pas encore faite (ni par le voyageur, ni par le signalement automatique). */
    static boolean declarable(BidEntity bid, ShoppingParcelEntity parcel) {
        return declarationAllowed(bid, parcel) && parcel.getStrayArrivalAt() == null;
    }
}
