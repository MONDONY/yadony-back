package com.yadony.api.emailotp.dto;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les trois requêtes qui portent une adresse (envoi, vérification, rattachement) refusent
 * les caractères hors ASCII : le prestataire d'envoi ne sait pas les acheminer, et
 * {@code @Email} seul les accepte.
 */
@DisplayName("Adresse e-mail des requêtes OTP : ASCII seulement")
class EmailOtpAsciiValidationTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void ouvrir() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void fermer() {
        factory.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"prénom.nom@gmail.com", "awa@société.fr", "koffi\u200B@gmail.com", "moussa@gmail.com\u00A0"})
    @DisplayName("refusée sur les trois requêtes")
    void refuseHorsAscii(String email) {
        assertThat(validator.validate(new EmailOtpSendRequest(email))).isNotEmpty();
        assertThat(validator.validate(new EmailOtpVerifyRequest(email, "123456"))).isNotEmpty();
        assertThat(validator.validate(new EmailOtpAttachRequest(email, "123456"))).isNotEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"user@example.com", "Prenom.Nom+yadony@sous-domaine.example.co", "a_b-c.d@x.io"})
    @DisplayName("adresse ASCII ordinaire : acceptée")
    void accepteAscii(String email) {
        assertThat(validator.validate(new EmailOtpSendRequest(email))).isEmpty();
        assertThat(validator.validate(new EmailOtpVerifyRequest(email, "123456"))).isEmpty();
        assertThat(validator.validate(new EmailOtpAttachRequest(email, "123456"))).isEmpty();
    }
}
