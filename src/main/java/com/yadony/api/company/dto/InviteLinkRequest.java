package com.yadony.api.company.dto;

import com.yadony.api.company.CompanyMemberRole;

import java.util.UUID;

/** Création d'un lien d'invitation : rôle ({@code null} = voyageur) et magasin (obligatoire pour un magasinier). */
public record InviteLinkRequest(CompanyMemberRole role, UUID storeId) {}
