package com.yadony.api.shopping;

import com.yadony.api.shopping.dto.ShoppingMerchantResponse;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.net.URI;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Catalogue des boutiques : le vrai fichier {@code shopping/merchants.yml} et la validation qui refuse le démarrage.
 */
class ShoppingMerchantCatalogTest {

    private static ShoppingMerchantCatalog parse(String yaml) {
        return ShoppingMerchantCatalog.parse("test.yml", yaml);
    }

    /** Une boutique valide ; {@code overrides} remplace ou ajoute des lignes (clé: valeur) sans toucher au reste. */
    private static String merchant(String code, int order, String... overrides) {
        java.util.Map<String, String> fields = new java.util.LinkedHashMap<>();
        fields.put("code", code);
        fields.put("name", "Boutique " + code);
        fields.put("startUrl", "https://www.exemple.fr/" + code);
        fields.put("categories", "[fashion]");
        fields.put("deliveryCountry", "FR");
        fields.put("order", String.valueOf(order));
        for (String o : overrides) {
            int i = o.indexOf(':');
            fields.put(o.substring(0, i).trim(), o.substring(i + 1).trim());
        }
        StringBuilder sb = new StringBuilder("  - ");
        boolean first = true;
        for (var e : fields.entrySet()) {
            sb.append(first ? "" : "    ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
            first = false;
        }
        return sb.toString();
    }

    private static String file(String... merchants) {
        return "merchants:\n" + String.join("", merchants);
    }

    private static void assertRefused(String yaml, String messagePart) {
        assertThatThrownBy(() -> parse(yaml))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("test.yml")
                .hasMessageContaining(messagePart);
    }

    // ── le vrai fichier ───────────────────────────────────────────────────────

    @Test
    void realCatalog_hasTheEightActiveMerchants_inOrder() {
        ShoppingMerchantCatalog catalog = new ShoppingMerchantCatalog(new DefaultResourceLoader());

        List<ShoppingMerchantResponse> active = catalog.active();

        assertThat(active).extracting(ShoppingMerchantResponse::code)
                .containsExactlyInAnyOrder("shein", "zara", "amazon", "asos", "hm", "zalando", "temu", "aliexpress");
        assertThat(active).extracting(ShoppingMerchantResponse::order).isSorted().doesNotHaveDuplicates();
        assertThat(active).allSatisfy(m -> {
            assertThat(URI.create(m.startUrl()).getScheme()).isEqualTo("https");
            assertThat(URI.create(m.startUrl()).getHost()).isNotBlank();
            assertThat(m.categories()).isNotEmpty();
            assertThat(m.deliveryDaysMin()).isBetween(1, 60);
            assertThat(m.deliveryDaysMax()).isBetween(m.deliveryDaysMin(), 60);
            assertThat(m.deliveryCountry()).isEqualTo("FR");
        });
        assertThat(active).filteredOn(m -> m.code().equals("amazon")).singleElement()
                .satisfies(m -> assertThat(m.categories()).containsExactly("fashion", "electronics", "home"));
        assertThat(active).filteredOn(m -> !List.of("amazon", "temu", "aliexpress").contains(m.code()))
                .allSatisfy(m -> assertThat(m.categories()).containsExactly("fashion"));
    }

    @Test
    void realCatalog_zaraMatchesTheContract() {
        ShoppingMerchantCatalog catalog = new ShoppingMerchantCatalog(new DefaultResourceLoader());

        assertThat(catalog.active()).filteredOn(m -> m.code().equals("zara")).singleElement()
                .isEqualTo(new ShoppingMerchantResponse("zara", "Zara", "https://www.zara.com/fr/",
                        List.of("fashion"), 3, 7, false, "FR", 3));
    }

    /** Fourchettes du propriétaire (15/12) : livraison chez le voyageur en France, en jours. */
    @Test
    void servesRangesAndSlowFlag() {
        ShoppingMerchantCatalog catalog = new ShoppingMerchantCatalog(new DefaultResourceLoader());

        assertThat(catalog.byCode("temu")).get().satisfies(m -> {
            assertThat(m.deliveryDaysMin()).isEqualTo(10);
            assertThat(m.deliveryDaysMax()).isEqualTo(25);
            assertThat(m.slowDelivery()).isTrue();
        });
        assertThat(catalog.byCode("amazon")).get().satisfies(m -> {
            assertThat(m.deliveryDaysMin()).isEqualTo(2);
            assertThat(m.deliveryDaysMax()).isEqualTo(5);
            assertThat(m.slowDelivery()).isFalse();
        });
        assertThat(catalog.active()).extracting(ShoppingMerchantResponse::code, ShoppingMerchantResponse::deliveryDaysMin,
                        ShoppingMerchantResponse::deliveryDaysMax)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("shein", 7, 14),
                        org.assertj.core.groups.Tuple.tuple("amazon", 2, 5),
                        org.assertj.core.groups.Tuple.tuple("zara", 3, 7),
                        org.assertj.core.groups.Tuple.tuple("asos", 4, 8),
                        org.assertj.core.groups.Tuple.tuple("hm", 3, 7),
                        org.assertj.core.groups.Tuple.tuple("zalando", 2, 5),
                        org.assertj.core.groups.Tuple.tuple("temu", 10, 25),
                        org.assertj.core.groups.Tuple.tuple("aliexpress", 15, 35));
        assertThat(catalog.byCode("inconnu")).isEmpty();
        assertThat(catalog.byCode(null)).isEmpty();
    }

    /** Les builds d'avant le lot 3 lisent encore {@code deliveryDays} : c'est la fin de fourchette (valeur prudente). */
    @Test
    void legacyDeliveryDaysIsRangeEnd() throws Exception {
        ShoppingMerchantCatalog catalog = new ShoppingMerchantCatalog(new DefaultResourceLoader());
        ShoppingMerchantResponse shein = catalog.byCode("shein").orElseThrow();

        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(shein);

        assertThat(json).contains("\"deliveryDays\":14").contains("\"deliveryDaysMin\":7")
                .contains("\"deliveryDaysMax\":14").contains("\"slowDelivery\":false")
                .contains("\"deliveryCountry\":\"FR\"");
    }

    @Test
    void temuAndAliexpressListedHttpsInOrder() {
        ShoppingMerchantCatalog catalog = new ShoppingMerchantCatalog(new DefaultResourceLoader());

        assertThat(catalog.active()).extracting(ShoppingMerchantResponse::order)
                .containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
        assertThat(catalog.active()).extracting(ShoppingMerchantResponse::code)
                .endsWith("temu", "aliexpress");
        assertThat(catalog.byCode("temu")).get().satisfies(m -> {
            assertThat(m.startUrl()).isEqualTo("https://www.temu.com/fr");
            assertThat(m.categories()).containsExactly("home", "fashion", "electronics", "other");
        });
        assertThat(catalog.byCode("aliexpress")).get().satisfies(m -> {
            assertThat(m.startUrl()).isEqualTo("https://fr.aliexpress.com/");
            assertThat(m.categories()).containsExactly("electronics", "home", "fashion", "other");
            assertThat(m.slowDelivery()).isTrue();
        });
        assertThat(ShoppingMerchantCatalog.SLOW_DELIVERY_DAYS).isEqualTo(15);
    }

    @Test
    void refusesLegacyDeliveryDaysKey() {
        assertRefused(file(merchant("a", 1, "deliveryDays: 8")), "clé inconnue : deliveryDays");
    }

    @Test
    void refusesMinAboveMax() {
        assertRefused(file(merchant("a", 1, "deliveryDaysMin: 9", "deliveryDaysMax: 5")), "deliveryDaysMin");
    }

    @Test
    void refusesOnlyOneBound() {
        assertRefused(file(merchant("a", 1, "deliveryDaysMin: 3")), "deliveryDaysMin");
        assertRefused(file(merchant("a", 1, "deliveryDaysMax: 3")), "deliveryDaysMin");
    }

    @Test
    void refusesBadCountry() {
        assertRefused(file(merchant("a", 1, "deliveryCountry: fra")), "deliveryCountry");
        assertRefused(file(merchant("a", 1, "deliveryCountry: fr")), "deliveryCountry");
        assertRefused(file(merchant("a", 1, "deliveryCountry: 12")), "deliveryCountry");
        assertRefused("merchants:\n  - code: a\n    name: A\n    startUrl: https://a.fr/\n    categories: [fashion]\n"
                + "    order: 1\n", "deliveryCountry");
    }

    @Test
    void realCatalog_isImmutable() {
        ShoppingMerchantCatalog catalog = new ShoppingMerchantCatalog(new DefaultResourceLoader());

        assertThatThrownBy(() -> catalog.active().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void missingResource_refusesStartup() {
        assertThatThrownBy(() -> new ShoppingMerchantCatalog(new DefaultResourceLoader(),
                "classpath:shopping/absent.yml"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("absent.yml");
    }

    // ── fichier valide ────────────────────────────────────────────────────────

    @Test
    void validFile_isSortedByOrder_inactiveOmitted_rangeOptional() {
        ShoppingMerchantCatalog catalog = parse(file(
                merchant("c", 30, "deliveryDaysMin: 60", "deliveryDaysMax: 60"),
                merchant("a", 10),
                merchant("ferme", 20, "active: false"),
                merchant("b", 25, "deliveryDaysMin: 1", "deliveryDaysMax: 14",
                        "categories: [home, other, beauty, sport, electronics]")));

        assertThat(catalog.active()).extracting(ShoppingMerchantResponse::code).containsExactly("a", "b", "c");
        assertThat(catalog.active().get(0).deliveryDaysMin()).isNull();
        assertThat(catalog.active().get(0).deliveryDays()).isNull();
        assertThat(catalog.active().get(0).slowDelivery()).isNull();
        assertThat(catalog.active().get(1).categories())
                .containsExactly("home", "other", "beauty", "sport", "electronics");
        assertThat(catalog.active().get(1).slowDelivery()).isFalse();
        assertThat(catalog.active().get(2).deliveryDays()).isEqualTo(60);
        assertThat(catalog.active().get(2).slowDelivery()).isTrue();
        assertThat(catalog.byCode("ferme")).isEmpty();
    }

    // ── fichiers invalides : le démarrage est refusé ─────────────────────────

    @Test
    void duplicateCode_refuses() {
        assertRefused(file(merchant("zara", 1), merchant("zara", 2)), "code en double");
    }

    @Test
    void invalidCode_refuses() {
        assertRefused(file(merchant("Zara", 1)), "code invalide");
        assertRefused(file(merchant("a".repeat(41), 1)), "code invalide");
        assertRefused(file(merchant("'a b'", 1)), "code invalide");
        assertRefused(file(merchant("''", 1)), "code invalide");
    }

    @Test
    void nameOutOfBounds_refuses() {
        assertRefused(file(merchant("a", 1, "name: ''")), "name");
        assertRefused(file(merchant("a", 1, "name: " + "x".repeat(81))), "name");
    }

    @Test
    void httpUrl_refuses() {
        assertRefused(file(merchant("a", 1, "startUrl: http://www.zara.com/fr/")), "startUrl");
    }

    @Test
    void urlWithoutHost_orMalformed_refuses() {
        assertRefused(file(merchant("a", 1, "startUrl: https:///fr")), "startUrl");
        assertRefused(file(merchant("a", 1, "startUrl: 'https://exa mple.fr/'")), "startUrl");
        assertRefused(file(merchant("a", 1, "startUrl: ''")), "startUrl");
    }

    @Test
    void urlWithCredentials_orDeceptiveHost_refuses() {
        assertRefused(file(merchant("a", 1, "startUrl: https://user:pass@www.zara.com/")), "startUrl");
        // l'hôte réel est evil.example : « www.zara.com » n'est que l'identifiant
        assertRefused(file(merchant("a", 1, "startUrl: https://www.zara.com@evil.example/")), "startUrl");
        assertRefused(file(merchant("a", 1, "startUrl: 'https://'")), "startUrl");
    }

    @Test
    void urlWithFragment_refuses() {
        assertRefused(file(merchant("a", 1, "startUrl: 'https://www.zara.com/fr/#panier'")), "startUrl");
    }

    @Test
    void duplicateCategory_refuses() {
        assertRefused(file(merchant("a", 1, "categories: [fashion, fashion]")), "catégorie en double");
    }

    @Test
    void yamlObjectTag_isRefusedBySafeConstructor_andKeepsTheCause() {
        String yaml = "merchants: !!javax.script.ScriptEngineManager [!!java.net.URLClassLoader "
                + "[[!!java.net.URL [\"http://exemple.invalid/\"]]]]\n";

        assertThatThrownBy(() -> parse(yaml))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("test.yml")
                .hasMessageContaining("illisible")
                .hasCauseInstanceOf(RuntimeException.class);
    }

    @Test
    void malformedYaml_keepsTheYamlCause_withLineAndColumn() {
        assertThatThrownBy(() -> parse("merchants: [\n  - a"))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(e -> assertThat(e.getCause().getMessage()).contains("line"));
    }

    @Test
    void unknownCategory_refuses() {
        assertRefused(file(merchant("a", 1, "categories: [fashion, jouets]")), "catégorie inconnue");
    }

    @Test
    void emptyOrMalformedCategories_refuses() {
        assertRefused(file(merchant("a", 1, "categories: []")), "categories");
        assertRefused(file(merchant("a", 1, "categories: fashion")), "categories");
    }

    @Test
    void duplicateOrder_refuses() {
        assertRefused(file(merchant("a", 1), merchant("b", 1)), "order en double");
    }

    @Test
    void duplicateOrder_refuses_evenWhenOneIsInactive() {
        assertRefused(file(merchant("a", 1), merchant("b", 1, "active: false")), "order en double");
    }

    @Test
    void deliveryDaysOutOfBounds_refuses() {
        assertRefused(file(merchant("a", 1, "deliveryDaysMin: 0", "deliveryDaysMax: 5")), "deliveryDaysMin");
        assertRefused(file(merchant("a", 1, "deliveryDaysMin: 2", "deliveryDaysMax: 61")), "deliveryDaysMax");
        assertRefused(file(merchant("a", 1, "deliveryDaysMin: cinq", "deliveryDaysMax: 5")), "deliveryDaysMin");
    }

    @Test
    void missingOrder_refuses() {
        assertRefused("merchants:\n  - code: a\n    name: A\n    startUrl: https://a.fr/\n    categories: [fashion]\n"
                + "    deliveryCountry: FR\n", "order");
    }

    @Test
    void invalidActive_refuses() {
        assertRefused(file(merchant("a", 1, "active: peut-etre")), "active");
    }

    @Test
    void unknownKey_refuses() {
        assertRefused(file(merchant("a", 1, "couleur: rouge")), "clé inconnue");
    }

    @Test
    void duplicateYamlKey_refuses() {
        assertRefused("merchants:\n  - code: a\n    code: b\n    name: A\n", "illisible");
    }

    @Test
    void unreadableOrMalformedRoot_refuses() {
        assertRefused("merchants: [", "illisible");
        assertRefused("- code: a", "merchants");
        assertRefused("merchants: pas-une-liste", "merchants");
        assertRefused("merchants:\n  - juste-un-texte\n", "illisible");
        assertRefused("", "merchants");
    }

    @Test
    void emptyList_refuses() {
        assertRefused("merchants: []", "aucune boutique");
    }

    @Test
    void noActiveMerchant_refuses() {
        assertRefused(file(merchant("a", 1, "active: false")), "aucune boutique active");
    }

    // ── boutique d'un hôte (D12 : la fenêtre de livraison ne croit pas le code déclaré) ──

    @Test
    void codesForHost_realCatalog_wholeDomainAndSubdomains() {
        ShoppingMerchantCatalog catalog = new ShoppingMerchantCatalog(new DefaultResourceLoader());

        assertThat(catalog.codesForHost("www.amazon.fr")).containsExactly("amazon");
        assertThat(catalog.codesForHost("amazon.fr")).containsExactly("amazon");
        assertThat(catalog.codesForHost("fr.aliexpress.com")).containsExactly("aliexpress");
        assertThat(catalog.codesForHost("m.aliexpress.com")).containsExactly("aliexpress");
        assertThat(catalog.codesForHost("www2.hm.com")).containsExactly("hm");
        assertThat(catalog.codesForHost("hm.com")).containsExactly("hm");
        assertThat(catalog.codesForHost("WWW.ZARA.COM")).containsExactly("zara");
        assertThat(catalog.codesForHost("www.zara.com.")).as("point final d'un nom complet").containsExactly("zara");
    }

    @Test
    void codesForHost_lookAlikesAndUnknownHosts_none() {
        ShoppingMerchantCatalog catalog = new ShoppingMerchantCatalog(new DefaultResourceLoader());

        for (String host : new String[]{"zara.com.evil.example", "evilzara.com", "www.zara.com.evil.example",
                "aliexpress.com.evil.example", "evilaliexpress.com", "amazon.fr.evil.example", "amazon.com", "com",
                "fr", "www.nike.com", "", "[2001:db8::1]"}) {
            assertThat(catalog.codesForHost(host)).as(host).isEmpty();
        }
        assertThat(catalog.codesForHost(null)).isEmpty();
    }

    @Test
    void codesForHost_neverAPublicSuffixNorASharedHost() {
        ShoppingMerchantCatalog catalog = parse(file(
                merchant("shopi", 1, "startUrl: https://boutique.myshopify.com/"),
                merchant("uk", 2, "startUrl: https://www.exemple.co.uk/"),
                merchant("marque", 3, "startUrl: https://fr.marque.com/"),
                merchant("pages", 4, "startUrl: https://www.boutique.github.io/")));

        // Hébergeur partagé : chaque sous-domaine est une boutique distincte, jamais le voisin ni le domaine commun.
        assertThat(catalog.codesForHost("boutique.myshopify.com")).containsExactly("shopi");
        assertThat(catalog.codesForHost("www.boutique.myshopify.com")).containsExactly("shopi");
        assertThat(catalog.codesForHost("attaque.myshopify.com")).isEmpty();
        assertThat(catalog.codesForHost("myshopify.com")).isEmpty();
        assertThat(catalog.codesForHost("boutique.github.io")).containsExactly("pages");
        assertThat(catalog.codesForHost("autre.github.io")).isEmpty();
        // Suffixe public à deux libellés : jamais le domaine de la boutique.
        assertThat(catalog.codesForHost("exemple.co.uk")).containsExactly("uk");
        assertThat(catalog.codesForHost("shop.exemple.co.uk")).containsExactly("uk");
        assertThat(catalog.codesForHost("autre.co.uk")).isEmpty();
        assertThat(catalog.codesForHost("co.uk")).isEmpty();
        // Domaine entier d'une boutique servie sous un sous-domaine de langue.
        assertThat(catalog.codesForHost("marque.com")).containsExactly("marque");
        assertThat(catalog.codesForHost("es.marque.com")).containsExactly("marque");
        assertThat(catalog.codesForHost("marque.com.evil.example")).isEmpty();
    }

    @Test
    void codesForHost_inactiveMerchant_none() {
        ShoppingMerchantCatalog catalog = parse(file(merchant("a", 1),
                merchant("b", 2, "startUrl: https://www.ferme.fr/", "active: false")));

        assertThat(catalog.codesForHost("www.ferme.fr")).isEmpty();
        assertThat(catalog.codesForHost("www.exemple.fr")).containsExactly("a");
    }
}
