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
    void realCatalog_hasTheSixActiveMerchants_inOrder() {
        ShoppingMerchantCatalog catalog = new ShoppingMerchantCatalog(new DefaultResourceLoader());

        List<ShoppingMerchantResponse> active = catalog.active();

        assertThat(active).extracting(ShoppingMerchantResponse::code)
                .containsExactlyInAnyOrder("shein", "zara", "amazon", "asos", "hm", "zalando");
        assertThat(active).extracting(ShoppingMerchantResponse::order).isSorted().doesNotHaveDuplicates();
        assertThat(active).allSatisfy(m -> {
            assertThat(URI.create(m.startUrl()).getScheme()).isEqualTo("https");
            assertThat(URI.create(m.startUrl()).getHost()).isNotBlank();
            assertThat(m.categories()).isNotEmpty();
            assertThat(m.deliveryDays()).isBetween(1, 60);
        });
        assertThat(active).filteredOn(m -> m.code().equals("amazon")).singleElement()
                .satisfies(m -> assertThat(m.categories()).containsExactly("fashion", "electronics", "home"));
        assertThat(active).filteredOn(m -> !m.code().equals("amazon"))
                .allSatisfy(m -> assertThat(m.categories()).containsExactly("fashion"));
    }

    @Test
    void realCatalog_zaraMatchesTheContract() {
        ShoppingMerchantCatalog catalog = new ShoppingMerchantCatalog(new DefaultResourceLoader());

        assertThat(catalog.active()).filteredOn(m -> m.code().equals("zara")).singleElement()
                .isEqualTo(new ShoppingMerchantResponse("zara", "Zara", "https://www.zara.com/fr/",
                        List.of("fashion"), 5, 3));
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
    void validFile_isSortedByOrder_inactiveOmitted_deliveryDaysOptional() {
        ShoppingMerchantCatalog catalog = parse(file(
                merchant("c", 30, "deliveryDays: 60"),
                merchant("a", 10),
                merchant("ferme", 20, "active: false"),
                merchant("b", 25, "deliveryDays: 1", "categories: [home, other, beauty, sport, electronics]")));

        assertThat(catalog.active()).extracting(ShoppingMerchantResponse::code).containsExactly("a", "b", "c");
        assertThat(catalog.active().get(0).deliveryDays()).isNull();
        assertThat(catalog.active().get(1).categories())
                .containsExactly("home", "other", "beauty", "sport", "electronics");
        assertThat(catalog.active().get(2).deliveryDays()).isEqualTo(60);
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
        assertRefused(file(merchant("a", 1, "deliveryDays: 0")), "deliveryDays");
        assertRefused(file(merchant("a", 1, "deliveryDays: 61")), "deliveryDays");
        assertRefused(file(merchant("a", 1, "deliveryDays: cinq")), "deliveryDays");
    }

    @Test
    void missingOrder_refuses() {
        assertRefused("merchants:\n  - code: a\n    name: A\n    startUrl: https://a.fr/\n    categories: [fashion]\n",
                "order");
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
}
