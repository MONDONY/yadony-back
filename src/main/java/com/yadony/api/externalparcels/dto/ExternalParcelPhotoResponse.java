package com.yadony.api.externalparcels.dto;

/** Photo téléversée : la clé à renvoyer à la création du colis, et une URL signée pour l'afficher. */
public record ExternalParcelPhotoResponse(String key, String url) {
}
