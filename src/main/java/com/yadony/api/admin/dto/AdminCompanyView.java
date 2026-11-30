package com.yadony.api.admin.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Ce que l'admin lit d'une société sur la fiche utilisateur : ses magasins, son équipe et ses liens d'invitation
 * encore actifs. Jamais un jeton ni son empreinte : le lien n'est identifié que par son id.
 */
public record AdminCompanyView(List<StoreView> stores, List<MemberView> members, List<InviteLinkView> activeInviteLinks) {

    /** Magasin (actif ou archivé). Le téléphone du magasin est visible de l'admin, comme de la société. */
    public record StoreView(UUID id, String name, String addressLabel, String city, String country, String status,
                            String phoneE164, long storekeeperCount) {
    }

    /** Membre de l'équipe (invité, à confirmer ou accepté) ; {@code storeId}/{@code storeName} nuls pour un voyageur. */
    public record MemberView(UUID memberId, String displayName, String role, String status, UUID storeId,
                             String storeName, OffsetDateTime invitedAt, OffsetDateTime respondedAt) {
    }

    /** Lien d'invitation ni utilisé, ni révoqué, ni expiré. */
    public record InviteLinkView(UUID id, String role, UUID storeId, String storeName, OffsetDateTime createdAt,
                                 OffsetDateTime expiresAt) {
    }
}
