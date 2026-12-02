package com.yadony.api.tracking.declaration.dto;

import jakarta.validation.constraints.NotBlank;

/** Photo ajoutée après coup sur une remise déjà confirmée. */
public record AttachPhotoRequest(@NotBlank String photoKey) {
}
