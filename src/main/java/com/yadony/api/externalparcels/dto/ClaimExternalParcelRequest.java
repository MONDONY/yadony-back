package com.yadony.api.externalparcels.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Size;
import org.springframework.util.StringUtils;

/**
 * « Ajouter à mes colis » : soit le numéro de suivi {@code DON-XXXXXXXX} (casse et tiret libres), soit le jeton du
 * lien de suivi reçu ({@code /c/{token}}, 43 caractères). Exactement un des deux ; une valeur blanche compte pour
 * absente.
 */
public record ClaimExternalParcelRequest(@Size(max = 40) String trackingNumber, @Size(max = 64) String token) {

    @JsonIgnore
    @AssertTrue(message = "exactly one of trackingNumber or token is required")
    public boolean isExactlyOne() {
        return StringUtils.hasText(trackingNumber) != StringUtils.hasText(token);
    }
}
