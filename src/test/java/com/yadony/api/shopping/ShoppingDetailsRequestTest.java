package com.yadony.api.shopping;

import com.yadony.api.matching.dto.BidCheckoutRequest;
import com.yadony.api.matching.dto.BidNegotiationStartRequest;
import com.yadony.api.matching.dto.BidRequest;
import com.yadony.api.matching.dto.ShoppingDetailsRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Validation du bloc {@code shopping} et compatibilité des trois requêtes de création : le bloc est validé en
 * cascade, et les constructeurs d'avant le shopping donnent un bloc absent.
 */
@DisplayName("Bloc shopping des requêtes de création")
class ShoppingDetailsRequestTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    private static ShoppingDetailsRequest details(String code, String name, LocalDate date) {
        return new ShoppingDetailsRequest(code, name, date, "https://www.zara.com/fr/cart", null);
    }

    private static Set<String> paths(Set<? extends ConstraintViolation<?>> violations) {
        return violations.stream().map(v -> v.getPropertyPath().toString())
                .collect(java.util.stream.Collectors.toSet());
    }

    @Test
    @DisplayName("bloc valide, code du marchand facultatif : aucune violation")
    void validBlock() {
        assertThat(validator.validate(details(null, "Zara", LocalDate.now().plusDays(3)))).isEmpty();
        assertThat(validator.validate(details("zara", "Zara", LocalDate.now().plusDays(3)))).isEmpty();
    }

    @Test
    @DisplayName("nom vide, date absente, code et nom trop longs : une violation par champ")
    void invalidBlock() {
        assertThat(paths(validator.validate(details(null, " ", null))))
                .containsExactlyInAnyOrder("merchantName", "expectedDeliveryDate");
        assertThat(paths(validator.validate(details("c".repeat(41), "n".repeat(81), LocalDate.now()))))
                .containsExactlyInAnyOrder("merchantCode", "merchantName");
    }

    @Test
    @DisplayName("preuve du panier : lien jusqu'à 500 caractères, clé de capture jusqu'à 300, les deux facultatifs ici")
    void cartProofLengths() {
        LocalDate date = LocalDate.now().plusDays(3);
        String url = "https://shop.test/" + "a".repeat(500 - "https://shop.test/".length());
        String key = "bids/" + "k".repeat(300 - "bids/".length());

        assertThat(validator.validate(new ShoppingDetailsRequest(null, "Zara", date, url, key))).isEmpty();
        assertThat(validator.validate(new ShoppingDetailsRequest(null, "Zara", date, null, null))).isEmpty();
        assertThat(paths(validator.validate(new ShoppingDetailsRequest(null, "Zara", date, url + "b", key + "k"))))
                .containsExactlyInAnyOrder("cartUrl", "cartCaptureKey");
    }

    @Test
    @DisplayName("le bloc d'une requête de création est validé en cascade (trois requêtes)")
    void blockIsCascadedOnTheThreeRequests() {
        ShoppingDetailsRequest bad = details(null, "", null);

        BidRequest firm = new BidRequest(new BigDecimal("5"), "Vêtements", "OTHER", "Awa", "+221771234567", true,
                "STRIPE", null, null, null, null, null, null, null, null, null, null, bad,
                new BigDecimal("40"), null);
        BidNegotiationStartRequest proposal = new BidNegotiationStartRequest(new BigDecimal("5"), "Vêtements",
                "OTHER", "Awa", "+221771234567", true, "STRIPE", null, null, null, new BigDecimal("50"), null,
                null, null, null, null, null, null, bad, new BigDecimal("40"), null);
        BidCheckoutRequest checkout = new BidCheckoutRequest(UUID.randomUUID(), new BigDecimal("5"), "Vêtements",
                "OTHER", "Awa", "+221771234567", true, null, null, null, null, null, null, null, null, bad,
                new BigDecimal("40"), null);

        assertThat(paths(validator.validate(firm))).contains("shopping.merchantName", "shopping.expectedDeliveryDate");
        assertThat(paths(validator.validate(proposal))).contains("shopping.merchantName");
        assertThat(paths(validator.validate(checkout))).contains("shopping.merchantName");
    }

    @Test
    @DisplayName("constructeurs d'avant le shopping : bloc absent, valeur et case douane conservées")
    void legacyConstructorsLeaveTheBlockAbsent() {
        BidRequest firm = new BidRequest(new BigDecimal("5"), "Vêtements", "OTHER", "Awa", "+221771234567", true,
                "CASH", null, null, null, null, null, null, null, null, null, null,
                new BigDecimal("40"), true);
        BidNegotiationStartRequest proposal = new BidNegotiationStartRequest(new BigDecimal("5"), "Vêtements",
                "OTHER", "Awa", "+221771234567", true, "CASH", null, null, null, new BigDecimal("50"), null,
                null, null, null, null, null, null, new BigDecimal("40"), true);
        BidCheckoutRequest checkout = new BidCheckoutRequest(UUID.randomUUID(), new BigDecimal("5"), "Vêtements",
                "OTHER", "Awa", "+221771234567", true, null, null, null, null, null, null, null, null,
                new BigDecimal("40"), true);

        assertThat(firm.shopping()).isNull();
        assertThat(firm.parcelValue()).isEqualByComparingTo("40");
        assertThat(firm.customsRiskAcknowledged()).isTrue();
        assertThat(proposal.shopping()).isNull();
        assertThat(proposal.parcelValue()).isEqualByComparingTo("40");
        assertThat(checkout.shopping()).isNull();
        assertThat(checkout.customsRiskAcknowledged()).isTrue();
    }
}
