package com.yadony.api.emailotp.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record EmailOtpSendRequest(
    @NotBlank(message = "{validation.email.required}")
    @Email(message = "{validation.email.invalid}")
    // Resend refuse toute adresse hors ASCII, et @Email seul l'accepte : sans ce contrôle,
    // le refus du prestataire remontait en 503 « réessayez » pour une adresse sans issue.
    @Pattern(regexp = "\\p{ASCII}*", message = "{validation.email.ascii-only}")
    String email
) {}
