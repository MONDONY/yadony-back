package com.yadony.api.matching.dto;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Validation des DTOs de négociation")
class BidNegotiationRequestValidationTest {

    private final Validator validator =
            Validation.buildDefaultValidatorFactory().getValidator();

    private BidNegotiationStartRequest valid(BigDecimal proposed, List<BidCustomItemRequest> custom) {
        return new BidNegotiationStartRequest(
                new BigDecimal("5.0"), "Vêtements", "CLOTHING",
                "Aminata Diallo", "+221701234567", true,
                "CASH", null, null, null,
                proposed, custom, null);
    }

    @Test
    @DisplayName("une proposition valide ne produit aucune violation")
    void validRequestPasses() {
        assertThat(validator.validate(valid(new BigDecimal("45.00"), null))).isEmpty();
    }

    @Test
    @DisplayName("le montant proposé est obligatoire")
    void proposedAmountIsRequired() {
        assertThat(validator.validate(valid(null, null))).isNotEmpty();
    }

    @Test
    @DisplayName("un montant hors bornes est refusé")
    void proposedAmountOutOfBoundsRejected() {
        assertThat(validator.validate(valid(new BigDecimal("0.00"), null))).isNotEmpty();
        assertThat(validator.validate(valid(new BigDecimal("1000001"), null))).isNotEmpty();
    }

    @Test
    @DisplayName("une ligne hors grille sans libellé est refusée")
    void customItemNeedsLabel() {
        var items = List.of(new BidCustomItemRequest("  ", 1, new BigDecimal("20.00")));
        assertThat(validator.validate(valid(new BigDecimal("45.00"), items))).isNotEmpty();
    }

    @Test
    @DisplayName("plus de 10 lignes hors grille est refusé")
    void customItemsAreCapped() {
        var one = new BidCustomItemRequest("Tapis", 1, new BigDecimal("5.00"));
        var items = java.util.Collections.nCopies(11, one);
        assertThat(validator.validate(valid(new BigDecimal("45.00"), items))).isNotEmpty();
    }

    @Test
    @DisplayName("une ligne hors grille sans montant est refusée")
    void customItemNeedsAmount() {
        var items = List.of(new BidCustomItemRequest("Tapis", 1, null));
        assertThat(validator.validate(valid(new BigDecimal("45.00"), items))).isNotEmpty();
    }

    @Test
    @DisplayName("une quantité hors bornes est refusée")
    void customItemQuantityIsBounded() {
        assertThat(validator.validate(valid(new BigDecimal("45.00"),
                List.of(new BidCustomItemRequest("Tapis", 0, new BigDecimal("5.00")))))).isNotEmpty();
        assertThat(validator.validate(valid(new BigDecimal("45.00"),
                List.of(new BidCustomItemRequest("Tapis", 100, new BigDecimal("5.00")))))).isNotEmpty();
    }

    @Test
    @DisplayName("la contre-offre exige un montant dans les bornes et un message court")
    void counterRequestIsValidated() {
        assertThat(validator.validate(
                new BidNegotiationCounterRequest(new BigDecimal("40.00"), "Je propose 40"))).isEmpty();
        assertThat(validator.validate(
                new BidNegotiationCounterRequest(null, null))).isNotEmpty();
        assertThat(validator.validate(
                new BidNegotiationCounterRequest(new BigDecimal("0.00"), null))).isNotEmpty();
        assertThat(validator.validate(
                new BidNegotiationCounterRequest(new BigDecimal("1000001"), null))).isNotEmpty();
        assertThat(validator.validate(
                new BidNegotiationCounterRequest(new BigDecimal("40.00"), "x".repeat(281)))).isNotEmpty();
    }

    // ── Destinataire désigné par nom et numéro (D4) : bornes des colonnes et caractères d'un numéro ──

    private BidNegotiationStartRequest proposal(String recipientName, String recipientPhone) {
        return new BidNegotiationStartRequest(
                new BigDecimal("5.0"), "Vêtements", "CLOTHING",
                recipientName, recipientPhone, true,
                "CASH", null, null, null,
                new BigDecimal("45.00"), null, null);
    }

    private BidRequest firmOffer(String recipientName, String recipientPhone) {
        return new BidRequest(new BigDecimal("5.0"), "Vêtements", "CLOTHING", recipientName, recipientPhone, true,
                "STRIPE", null, null, null, null, null, null);
    }

    private java.util.Set<String> violatedFields(Object request) {
        return validator.validate(request).stream().map(v -> v.getPropertyPath().toString())
                .collect(java.util.stream.Collectors.toSet());
    }

    @Test
    @DisplayName("destinataire : nom de 200 et numéro de 30 caractères acceptés, 201 et 31 refusés (422, jamais un 500 de la base)")
    void recipientLengthsFollowTheColumns() {
        String phone30 = "+221 77 123 45 67 89 01 23 456";
        assertThat(phone30).hasSize(30);
        for (java.util.function.BiFunction<String, String, Object> build :
                java.util.List.<java.util.function.BiFunction<String, String, Object>>of(this::proposal, this::firmOffer)) {
            assertThat(violatedFields(build.apply("a".repeat(200), phone30))).isEmpty();
            assertThat(violatedFields(build.apply("a".repeat(201), "+221701234567")))
                    .containsExactly("recipientName");
            assertThat(violatedFields(build.apply("Aminata Diallo", phone30 + "7")))
                    .containsExactly("recipientPhone");
        }
    }

    @Test
    @DisplayName("numéro du destinataire : chiffres, espaces et + . - ( ) acceptés ; lettres et autres signes refusés")
    void recipientPhoneCharacters() {
        for (String ok : new String[]{"+221701234567", "77 123 45 67", "0771234567", "+33 (0)6.12.34-56-78", "", null}) {
            assertThat(violatedFields(proposal("Aminata Diallo", ok))).as(String.valueOf(ok)).isEmpty();
            assertThat(violatedFields(firmOffer("Aminata Diallo", ok))).as(String.valueOf(ok)).isEmpty();
        }
        for (String refused : new String[]{"abc", "+221 70 12 34 56 7x", "77/123/45/67", "+221\u00A0701234567",
                "+221\u202E701234567", "77 12 34\n56"}) {
            assertThat(violatedFields(proposal("Aminata Diallo", refused))).as(refused)
                    .containsExactly("recipientPhone");
            assertThat(violatedFields(firmOffer("Aminata Diallo", refused))).as(refused)
                    .containsExactly("recipientPhone");
        }
    }

    @Test
    @DisplayName("la description, la catégorie et le destinataire sont obligatoires")
    void mandatoryFieldsAreEnforced() {
        var missingDescription = new BidNegotiationStartRequest(
                new BigDecimal("5.0"), "  ", "CLOTHING",
                "Aminata Diallo", "+221701234567", true,
                "CASH", null, null, null,
                new BigDecimal("45.00"), null, null);
        assertThat(validator.validate(missingDescription)).isNotEmpty();

        var missingDisclaimer = new BidNegotiationStartRequest(
                new BigDecimal("5.0"), "Vêtements", "CLOTHING",
                "Aminata Diallo", "+221701234567", null,
                "CASH", null, null, null,
                new BigDecimal("45.00"), null, null);
        assertThat(validator.validate(missingDisclaimer)).isNotEmpty();
    }
}
