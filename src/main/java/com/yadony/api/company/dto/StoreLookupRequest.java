package com.yadony.api.company.dto;

import jakarta.validation.constraints.Size;

/**
 * Corps de {@code POST /company/stores/{storeId}/lookup} : la saisie brute du guichet. Elle voyage dans le corps et non
 * dans l'URL : l'URL d'un colis hors Yadony ({@code /c/{jeton}}) contient un jeton secret que les journaux d'accès
 * (nginx, proxys) ne doivent jamais enregistrer. Au plus 2048 caractères (422 au-delà) ; absente ou vide, la
 * recherche rend {@code NOT_FOUND}.
 */
public record StoreLookupRequest(@Size(max = 2048) String q) {}
