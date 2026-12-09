package com.yadony.api.matching;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.PublicPriceGridResponse;
import com.yadony.api.payments.currency.ActiveCurrencyResolver;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Grille de prix d'un GP Pro vue depuis son profil public.
 *
 * <p>Réservée aux GP Pro : pour tout autre compte, comme pour un compte inconnu ou masqué par un
 * blocage, la réponse est le même 404. Le blocage est vérifié avant toute lecture en base.
 */
@Service
public class PublicPriceGridService {

    private final UserRepository userRepository;
    private final BlockVisibility blockVisibility;
    private final PriceGridItemRepository gridRepo;
    private final PriceGridService priceGridService;
    private final ActiveCurrencyResolver activeCurrencyResolver;

    public PublicPriceGridService(UserRepository userRepository,
                                  BlockVisibility blockVisibility,
                                  PriceGridItemRepository gridRepo,
                                  PriceGridService priceGridService,
                                  ActiveCurrencyResolver activeCurrencyResolver) {
        this.userRepository = userRepository;
        this.blockVisibility = blockVisibility;
        this.gridRepo = gridRepo;
        this.priceGridService = priceGridService;
        this.activeCurrencyResolver = activeCurrencyResolver;
    }

    @Transactional(readOnly = true)
    public PublicPriceGridResponse getPublicGrid(UUID travelerId, UUID viewerId) {
        blockVisibility.assertVisible(viewerId, travelerId);
        boolean gpPro = userRepository.findById(travelerId).map(UserEntity::isGpPro).orElse(false);
        if (!gpPro) {
            throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found");
        }
        var items = gridRepo.findByTravelerIdOrderByPositionAsc(travelerId).stream()
                .map(e -> new PublicPriceGridResponse.Item(e.getLabel(),
                        priceGridService.displayPrice(e.getUnitPriceNet(), travelerId)))
                .toList();
        return new PublicPriceGridResponse(activeCurrencyResolver.resolve(travelerId),
                priceGridService.displaysPriceBeforeServiceFee(), items);
    }
}
