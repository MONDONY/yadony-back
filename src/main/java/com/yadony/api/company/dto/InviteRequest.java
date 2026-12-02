package com.yadony.api.company.dto;

import com.yadony.api.company.CompanyMemberRole;
import jakarta.validation.constraints.NotBlank;

import java.util.UUID;

/** Invitation par identifiant. Sans rôle : voyageur. Un magasinier porte obligatoirement son magasin. */
public record InviteRequest(@NotBlank String username, CompanyMemberRole role, UUID storeId) {}
