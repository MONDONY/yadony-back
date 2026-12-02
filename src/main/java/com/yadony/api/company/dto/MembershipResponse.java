package com.yadony.api.company.dto;

import java.util.UUID;

/**
 * Une appartenance acceptée d'une personne à l'équipe d'une société : la société, son rôle et, pour un magasinier,
 * son magasin. Jamais de numéro de téléphone.
 */
public record MembershipResponse(UUID linkId, UUID companyId, String companyName, String role, UUID storeId,
                                 String storeName) {}
