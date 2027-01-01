package com.yadony.api.admin.userview;

import com.yadony.api.admin.dto.AdminWalletResponse;
import com.yadony.api.admin.userview.dto.AdminUserOverviewResponse.MoneyAmount;
import com.yadony.api.payments.wallet.WalletAccountEntity;
import com.yadony.api.payments.wallet.WalletAccountRepository;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Soldes de portefeuille à afficher à côté d'un utilisateur (liste et fiche admin) : lecture simple, sans le
 * calcul du remboursable, qui peut interroger Stripe.
 */
@Component
public class AdminWalletBalances {

    private final WalletAccountRepository accounts;

    public AdminWalletBalances(WalletAccountRepository accounts) {
        this.accounts = accounts;
    }

    /** Un montant par compte ouvert, trié par devise ; liste vide si aucun compte. */
    public List<MoneyAmount> of(UUID userId) {
        return ofAll(List.of(userId)).getOrDefault(userId, List.of());
    }

    /** Une seule requête pour toute la page ; un utilisateur sans compte est absent de la table. */
    public Map<UUID, List<MoneyAmount>> ofAll(Collection<UUID> userIds) {
        if (userIds.isEmpty()) {
            return Map.of();
        }
        return accounts.findAllByUserIdIn(userIds).stream()
                .sorted(Comparator.comparing(WalletAccountEntity::getCurrency))
                .collect(Collectors.groupingBy(WalletAccountEntity::getUserId, Collectors.mapping(
                        w -> new MoneyAmount(w.getCurrency(), AdminWalletResponse.toCents(w.getBalance())),
                        Collectors.toList())));
    }
}
