package com.yadony.api.common;

import com.yadony.api.auth.UserEntity;
import org.springframework.http.HttpStatus;

import java.time.Instant;

/**
 * Messagerie coupée par un admin ({@link UserEntity#isMessagingMuted}) : le texte libre joint à une négociation est une
 * façon d'écrire à l'autre partie, soumis à la même sanction qu'un message, une photo ou un appel. La note d'un trajet
 * dédié, réservé à un seul expéditeur, en est une aussi ; celle d'un trajet public ne s'adresse à personne.
 *
 * <p>Deux règles. Une proposition ou un accord portant un texte est refusé ({@link #assertMayWrite}) : la personne
 * recommence sans lui. Un refus n'est jamais bloqué, seul son texte est retiré ({@link #visibleWords}).
 */
public final class MessagingMute {

    private MessagingMute() {}

    /** 403 {@code messaging-muted} si {@code author} est coupé et que {@code words} n'est pas vide. */
    public static void assertMayWrite(UserEntity author, String words) {
        if (isWithheld(author, words)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "messaging-muted",
                    "problem.negotiation-messaging-muted");
        }
    }

    /** {@code words}, ou {@code null} si {@code author} est coupé : l'autre partie ne les lira pas. */
    public static String visibleWords(UserEntity author, String words) {
        return isWithheld(author, words) ? null : words;
    }

    private static boolean isWithheld(UserEntity author, String words) {
        return words != null && !words.isBlank() && author != null && author.isMessagingMuted(Instant.now());
    }
}
