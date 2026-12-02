package com.yadony.api.company.dto;

import com.yadony.api.company.CompanyMemberRole;

/** Aperçu d'un lien d'invitation valide : société, rôle proposé, magasin (magasinier seulement). Sans téléphone. */
public record InviteLinkPreview(String companyName, CompanyMemberRole role, String storeName) {}
