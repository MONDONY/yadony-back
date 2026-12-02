package com.yadony.api.tracking.declaration;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/**
 * Destinataires que le voyageur ne voit plus, lus depuis la liste « à confirmer » (écrans 6 et 8 : « Pour Kadi T. »).
 * Implémenté dans {@code matching/reception/} ({@code RecipientVisibilityAdapter}), même découpage que
 * {@code BidDeclarationsPort} : la règle ({@code ReceptionLinkStatus#hidesRecipientFromTraveler}, celle de la fiche du
 * colis) reste dans son paquet, aucun service injecté d'un paquet à l'autre.
 */
public interface RecipientVisibilityPort {

    /** Aucun destinataire masqué (port absent, tests unitaires). */
    RecipientVisibilityPort NONE = bidIds -> Set.of();

    /**
     * Colis, parmi {@code bidIds}, dont le destinataire a refusé le colis ou s'en est retiré : son nom ne doit plus
     * être montré au voyageur. Une seule lecture pour tout le lot, jamais une par colis.
     */
    Set<UUID> hiddenFromTraveler(Collection<UUID> bidIds);
}
