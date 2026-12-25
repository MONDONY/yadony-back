package com.yadony.api.common.i18n;

import org.springframework.context.MessageSource;
import org.springframework.http.HttpHeaders;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * Résout les {@link Messages} dans la langue d'un utilisateur ou de la requête
 * HTTP courante. La langue d'un utilisateur est lue via {@link UserLanguageLookup}
 * (implémenté dans {@code auth}, pour que {@code common} ne dépende pas de ce
 * module) ; celle de la requête vient de l'en-tête {@code Accept-Language}.
 * Français par défaut dans tous les cas ambigus : utilisateur inconnu, supprimé
 * ou {@code null}, en-tête absent ou hors requête HTTP (tâche planifiée, appel
 * asynchrone).
 */
public class MessagesResolver {

    private final MessageSource source;
    private final UserLanguageLookup users;

    public MessagesResolver(MessageSource source, UserLanguageLookup users) {
        this.source = source;
        this.users = users;
    }

    public Messages of(AppLanguage language) {
        return new Messages(source, language);
    }

    /**
     * Langue de l'utilisateur ; FR si null, inconnu ou supprimé (le port n'est
     * pas appelé pour un identifiant null).
     */
    public Messages forUser(UUID userId) {
        if (userId == null) {
            return of(AppLanguage.FR);
        }
        return of(users.languageOf(userId).orElse(AppLanguage.FR));
    }

    /**
     * Texte dans toutes les langues, celle de l'utilisateur donné servant de texte par défaut : à employer quand le
     * texte est écrit une fois mais lu par plusieurs personnes.
     */
    public LocalizedText inEveryLanguage(UUID defaultUserId, Function<Messages, String> text) {
        Map<String, String> byLanguage = new HashMap<>();
        for (AppLanguage language : AppLanguage.values()) {
            byLanguage.put(language.code(), text.apply(of(language)));
        }
        return new LocalizedText(byLanguage.get(forUser(defaultUserId).language().code()), byLanguage);
    }

    /**
     * Accept-Language de la requête courante, FR sans requête.
     */
    public AppLanguage requestLanguage() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servletAttributes) {
            String header = servletAttributes.getRequest().getHeader(HttpHeaders.ACCEPT_LANGUAGE);
            return AppLanguage.fromAcceptLanguage(header);
        }
        return AppLanguage.FR;
    }

    public Messages forRequest() {
        return of(requestLanguage());
    }

    /**
     * Comme {@link #forRequest()}, mais anglais quand la requête n'envoie pas d'{@code Accept-Language}
     * (ou hors requête HTTP) : réponses de validation, historiquement en anglais sans en-tête.
     */
    public Messages forRequestEnglishByDefault() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servletAttributes) {
            String header = servletAttributes.getRequest().getHeader(HttpHeaders.ACCEPT_LANGUAGE);
            if (header != null && !header.isBlank()) {
                return of(AppLanguage.fromAcceptLanguage(header));
            }
        }
        return of(AppLanguage.EN);
    }
}
