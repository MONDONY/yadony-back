package com.yadony.api.shopping;

import com.yadony.api.shopping.dto.ShoppingMerchantResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Liste des boutiques de la vitrine Shopping, lue une fois au démarrage dans {@code shopping/merchants.yml} (un seul
 * fichier pour tous les environnements ; une modification n'a d'effet qu'après un déploiement du back). Un fichier
 * invalide fait échouer le démarrage : jamais de boutique mal formée servie à l'app (même doctrine que
 * {@code KnowledgeBaseLoader}).
 *
 * <p>Règles : code unique {@code [a-z0-9-]{1,40}}, nom de 1 à 80 caractères, {@code startUrl} en https avec un hôte,
 * catégories dans la liste fermée {@link #CATEGORIES} (au moins une), fourchette {@code deliveryDaysMin} /
 * {@code deliveryDaysMax} de 1 à 60 (les deux ou aucune, min ≤ max), {@code deliveryCountry} ISO alpha-2 obligatoire,
 * {@code order} obligatoire et unique (boutiques inactives comprises), {@code active} vrai par défaut. L'ancienne clé
 * {@code deliveryDays} est inconnue (refusée). Les catégories restent des codes : l'app les traduit.
 */
@Component
public class ShoppingMerchantCatalog {

    static final String DEFAULT_LOCATION = "classpath:shopping/merchants.yml";
    static final List<String> CATEGORIES = List.of("fashion", "electronics", "beauty", "home", "sport", "other");
    /** Fin de fourchette (en jours) à partir de laquelle une boutique livre lentement : date de livraison figée. */
    public static final int SLOW_DELIVERY_DAYS = 15;
    private static final Set<String> KEYS = Set.of("code", "name", "startUrl", "categories", "deliveryDaysMin",
            "deliveryDaysMax", "deliveryCountry", "order", "active");
    private static final Pattern COUNTRY = Pattern.compile("[A-Z]{2}");
    private static final Pattern CODE = Pattern.compile("[a-z0-9-]{1,40}");
    private static final int MAX_NAME = 80;
    private static final int MAX_DELIVERY_DAYS = 60;

    private final List<ShoppingMerchantResponse> active;
    /** Hôte du {@code startUrl} de chaque boutique active (code → hôte), dans l'ordre de la vitrine. */
    private final Map<String, String> siteHosts;

    @Autowired
    public ShoppingMerchantCatalog(ResourceLoader resourceLoader) {
        this(resourceLoader, DEFAULT_LOCATION);
    }

    ShoppingMerchantCatalog(ResourceLoader resourceLoader, String location) {
        this(read(resourceLoader.getResource(location)));
    }

    private ShoppingMerchantCatalog(List<ShoppingMerchantResponse> active) {
        this.active = active;
        Map<String, String> hosts = new LinkedHashMap<>();
        // startUrl déjà validé à la lecture (https, hôte non vide) : URI le relit sans erreur.
        active.forEach(m -> hosts.put(m.code(), URI.create(m.startUrl()).getHost()));
        this.siteHosts = Collections.unmodifiableMap(hosts);
    }

    /** Boutiques actives, triées par {@code order} ; liste immuable. */
    public List<ShoppingMerchantResponse> active() {
        return active;
    }

    /** Boutique active de ce code ; vide pour un code inconnu, nul ou une boutique inactive. */
    public Optional<ShoppingMerchantResponse> byCode(String code) {
        if (code == null) {
            return Optional.empty();
        }
        return active.stream().filter(m -> m.code().equals(code)).findFirst();
    }

    /**
     * Codes des boutiques actives dont le site couvre {@code host} : hôte de leur {@code startUrl}, domaine entier et
     * sous-domaines, jamais un suffixe public ni un hébergeur partagé ({@link ShoppingSiteHosts#sameSite}, règle de
     * l'app). Dans l'ordre de la vitrine ; vide pour un hôte nul, vide ou hors vitrine.
     */
    public List<String> codesForHost(String host) {
        if (ShoppingSiteHosts.normalized(host).isEmpty()) {
            return List.of();
        }
        List<String> codes = new ArrayList<>();
        siteHosts.forEach((code, siteHost) -> {
            if (ShoppingSiteHosts.sameSite(host, siteHost)) {
                codes.add(code);
            }
        });
        return codes;
    }

    /** Lit et valide un fichier ; {@code where} nomme la source dans les messages d'erreur. */
    static ShoppingMerchantCatalog parse(String where, String yaml) {
        return new ShoppingMerchantCatalog(parseActive(where, yaml));
    }

    private static List<ShoppingMerchantResponse> read(Resource resource) {
        try {
            return parseActive(resource.getDescription(), resource.getContentAsString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("Boutiques Shopping illisibles : " + resource.getDescription(), e);
        }
    }

    private static List<ShoppingMerchantResponse> parseActive(String where, String yaml) {
        Object parsed;
        try {
            LoaderOptions options = new LoaderOptions();
            // Deux « code: » dans une boutique : SnakeYAML garderait le dernier sans rien dire.
            options.setAllowDuplicateKeys(false);
            parsed = new Yaml(new SafeConstructor(options)).load(yaml);
        } catch (RuntimeException e) {
            // La cause garde la ligne et la colonne YAML pour qui lit le journal de démarrage.
            throw invalid(where, "fichier illisible", e);
        }
        if (!(parsed instanceof Map<?, ?> root) || !(root.get("merchants") instanceof List<?> entries)) {
            throw invalid(where, "liste « merchants » manquante");
        }
        if (entries.isEmpty()) {
            throw invalid(where, "aucune boutique");
        }
        Set<String> codes = new HashSet<>();
        Set<Integer> orders = new HashSet<>();
        List<ShoppingMerchantResponse> result = new ArrayList<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> m)) {
                throw invalid(where, "boutique illisible");
            }
            for (Object key : m.keySet()) {
                if (!KEYS.contains(String.valueOf(key))) {
                    throw invalid(where, "clé inconnue : " + key);
                }
            }
            String code = code(where, m.get("code"));
            if (!codes.add(code)) {
                throw invalid(where, "code en double : " + code);
            }
            String name = name(where, code, m.get("name"));
            String startUrl = startUrl(where, code, m.get("startUrl"));
            List<String> categories = categories(where, code, m.get("categories"));
            Integer daysMin = deliveryDays(where, code, "deliveryDaysMin", m.get("deliveryDaysMin"));
            Integer daysMax = deliveryDays(where, code, "deliveryDaysMax", m.get("deliveryDaysMax"));
            if ((daysMin == null) != (daysMax == null)) {
                throw invalid(where, "deliveryDaysMin et deliveryDaysMax vont ensemble (" + code + ")");
            }
            if (daysMin != null && daysMin > daysMax) {
                throw invalid(where, "deliveryDaysMin doit être inférieur ou égal à deliveryDaysMax (" + code + ")");
            }
            Boolean slow = daysMax == null ? null : daysMax >= SLOW_DELIVERY_DAYS;
            ShoppingMerchantResponse merchant = new ShoppingMerchantResponse(code, name, startUrl, categories,
                    daysMin, daysMax, slow, country(where, code, m.get("deliveryCountry")),
                    order(where, code, m.get("order")));
            if (!orders.add(merchant.order())) {
                throw invalid(where, "order en double : " + merchant.order() + " (" + code + ")");
            }
            Object activeFlag = m.containsKey("active") ? m.get("active") : Boolean.TRUE;
            if (!(activeFlag instanceof Boolean isActive)) {
                throw invalid(where, "active doit être vrai ou faux (" + code + ")");
            }
            if (isActive) {
                result.add(merchant);
            }
        }
        if (result.isEmpty()) {
            throw invalid(where, "aucune boutique active");
        }
        result.sort(Comparator.comparingInt(ShoppingMerchantResponse::order));
        return List.copyOf(result);
    }

    private static String code(String where, Object value) {
        if (!(value instanceof String code) || !CODE.matcher(code).matches()) {
            throw invalid(where, "code invalide : " + value);
        }
        return code;
    }

    private static String name(String where, String code, Object value) {
        if (!(value instanceof String name) || name.isBlank() || name.length() > MAX_NAME) {
            throw invalid(where, "name vide ou trop long (" + code + ")");
        }
        return name;
    }

    private static String startUrl(String where, String code, Object value) {
        if (value instanceof String url) {
            try {
                URI uri = new URI(url);
                // Ni identifiant (https://www.zara.com@evil.example/ a pour hôte réel evil.example), ni fragment.
                if ("https".equals(uri.getScheme()) && uri.getHost() != null && !uri.getHost().isBlank()
                        && uri.getUserInfo() == null && uri.getRawFragment() == null) {
                    return url;
                }
            } catch (java.net.URISyntaxException ignored) {
                // tombe dans l'erreur ci-dessous
            }
        }
        throw invalid(where, "startUrl doit être une adresse https avec un hôte, sans identifiant ni fragment ("
                + code + ")");
    }

    private static List<String> categories(String where, String code, Object value) {
        if (!(value instanceof List<?> list) || list.isEmpty()) {
            throw invalid(where, "categories doit être une liste non vide (" + code + ")");
        }
        List<String> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String category) || !CATEGORIES.contains(category)) {
                throw invalid(where, "catégorie inconnue : " + item + " (" + code + ")");
            }
            if (result.contains(category)) {
                throw invalid(where, "catégorie en double : " + category + " (" + code + ")");
            }
            result.add(category);
        }
        return List.copyOf(result);
    }

    private static Integer deliveryDays(String where, String code, String key, Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Integer days) || days < 1 || days > MAX_DELIVERY_DAYS) {
            throw invalid(where, key + " doit être un entier de 1 à " + MAX_DELIVERY_DAYS + " (" + code + ")");
        }
        return days;
    }

    private static String country(String where, String code, Object value) {
        if (!(value instanceof String country) || !COUNTRY.matcher(country).matches()) {
            throw invalid(where, "deliveryCountry doit être un code pays ISO de deux majuscules, comme FR (" + code
                    + ")");
        }
        return country;
    }

    private static int order(String where, String code, Object value) {
        if (!(value instanceof Integer order)) {
            throw invalid(where, "order manquant ou non entier (" + code + ")");
        }
        return order;
    }

    private static IllegalStateException invalid(String where, String reason) {
        return invalid(where, reason, null);
    }

    private static IllegalStateException invalid(String where, String reason, Throwable cause) {
        return new IllegalStateException("Boutiques Shopping invalides (" + where + ") : " + reason, cause);
    }
}
