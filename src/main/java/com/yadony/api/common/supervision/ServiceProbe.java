package com.yadony.api.common.supervision;

/**
 * Vérification légère d'un service, fournie par le package qui le possède (la supervision ne
 * dépend d'aucun d'eux). Lancée seulement quand un administrateur regarde la page « En direct ».
 *
 * <p>Un {@link #check()} ne modifie rien chez le prestataire, n'envoie rien à personne et lève
 * une exception en cas d'échec.
 */
public interface ServiceProbe {

    ObservedService service();

    /** Faux quand le service n'est pas configuré sur cet environnement. */
    default boolean enabled() {
        return true;
    }

    void check() throws Exception;
}
