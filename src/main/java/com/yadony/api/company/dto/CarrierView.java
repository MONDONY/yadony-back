package com.yadony.api.company.dto;

import com.yadony.api.auth.UserEntity;

import java.util.UUID;

/** Porteur d'un trajet tel que le voient l'expéditeur et la société : jamais de numéro de téléphone. */
public record CarrierView(UUID id, String username, String displayName) {

    public static CarrierView of(UserEntity user) {
        return new CarrierView(user.getId(), user.getUsername(), user.publicDisplayName());
    }
}
