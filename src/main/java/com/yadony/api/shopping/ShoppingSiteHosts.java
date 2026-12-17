package com.yadony.api.shopping;

import java.util.Locale;
import java.util.Set;

/**
 * Un hôte est-il sur le site d'une boutique de la vitrine ? Même règle que l'app ({@code shoppingIsSameSite},
 * {@code shopping_product_snapshot.dart}) : le domaine entier de la boutique et ses sous-domaines
 * ({@code m.aliexpress.com} et {@code aliexpress.com} sur le site {@code fr.aliexpress.com}), jamais un suffixe public
 * ({@code com}, {@code co.uk}) ni un hébergeur partagé ({@code myshopify.com} : chaque sous-domaine y est une boutique
 * distincte). Comparaison par libellés entiers : {@code zara.com.evil.example} et {@code evilzara.com} ne sont jamais
 * Zara. Logique pure, sans réseau ni DNS.
 */
final class ShoppingSiteHosts {

    /** Hébergeurs partagés : chaque sous-domaine est un marchand distinct, jamais le même site que son voisin. */
    static final Set<String> SHARED_HOSTING_DOMAINS = Set.of("myshopify.com", "wixsite.com", "github.io",
            "netlify.app", "vercel.app", "square.site", "blogspot.com", "webflow.io", "pages.dev", "herokuapp.com");

    /** Premiers libellés des suffixes publics à deux libellés courants ({@code co.uk}, {@code com.br}, {@code gouv.fr}). */
    private static final Set<String> PUBLIC_SECOND_LEVELS = Set.of("ac", "co", "com", "edu", "go", "gob", "gouv",
            "gov", "ltd", "mil", "ne", "net", "nic", "or", "org", "plc", "sch");

    private ShoppingSiteHosts() {
    }

    /**
     * Hôte comparable : minuscules, sans le point final d'un nom complet ({@code www.zara.com.}) ; vide pour un hôte
     * absent.
     */
    static String normalized(String host) {
        if (host == null) {
            return "";
        }
        String value = host.strip().toLowerCase(Locale.ROOT);
        return value.endsWith(".") ? value.substring(0, value.length() - 1) : value;
    }

    /**
     * {@code host} est-il sur le site {@code siteHost} d'une boutique : même hôte, l'un sous-domaine de l'autre, ou
     * sous-domaine du domaine parent de {@code siteHost} quand ce parent n'est ni un suffixe public ni un hébergeur
     * partagé.
     */
    static boolean sameSite(String host, String siteHost) {
        String x = normalized(host);
        String site = normalized(siteHost);
        if (related(x, site)) {
            return true;
        }
        int dot = site.indexOf('.');
        if (dot < 0) {
            return false;
        }
        String parent = site.substring(dot + 1);
        return isParentDomain(parent) && related(x, parent);
    }

    /** Même hôte, ou l'un sous-domaine de l'autre, le parent pouvant l'être ({@link #isParentDomain}). */
    private static boolean related(String x, String y) {
        if (x.isEmpty() || y.isEmpty()) {
            return false;
        }
        if (x.equals(y)) {
            return true;
        }
        return (x.endsWith("." + y) && isParentDomain(y)) || (y.endsWith("." + x) && isParentDomain(x));
    }

    /**
     * {@code host} peut-il être le domaine « parent » d'un autre : au moins deux libellés non vides, ni un suffixe
     * public à deux libellés (premier libellé de {@link #PUBLIC_SECOND_LEVELS} suivi d'un pays sur deux lettres), ni un
     * hébergeur partagé.
     */
    static boolean isParentDomain(String host) {
        if (SHARED_HOSTING_DOMAINS.contains(host)) {
            return false;
        }
        String[] labels = host.split("\\.", -1);
        if (labels.length < 2) {
            return false;
        }
        for (String label : labels) {
            if (label.isEmpty()) {
                return false;
            }
        }
        return !(labels.length == 2 && labels[1].length() == 2 && PUBLIC_SECOND_LEVELS.contains(labels[0]));
    }
}
