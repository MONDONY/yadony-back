package com.yadony.api.vitrine.dto;

/** Corps de {@code PUT /me/vitrine/tagline}. Null ou vide efface la phrase. */
public record TaglineRequest(String tagline) {
}
