package com.yadony.api.shopping;

import com.yadony.api.shopping.dto.ShoppingMerchantsResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * État public du drapeau shopping, sous {@code /config} (public sans authentification, comme tout
 * {@code /config/**}, {@code SecurityConfig}). Lecture seule : l'app masque ou montre le choix « Je l'achète en ligne »
 * selon {@code enabled}, et lit les réglages qu'elle affiche ou applique à son choix de date : délai minimal entre la
 * livraison et le départ ({@code minDaysBeforeDeparture}), report maximal ({@code deferralMaxDays}), délai de retrait
 * d'un carton orphelin ({@code strayPickupDays}), espèces à la livraison permises ({@code cashAllowed}, lot 4 : absent =
 * faux pour l'app, qui ne propose alors pas les espèces), logos des boutiques permis ({@code logosEnabled} : absent =
 * faux, l'app écrit le nom seul). {@code GET /config/shopping-merchants} sert la liste des
 * boutiques de la vitrine (catégories en codes, champs nuls absents, boutiques inactives omises), même drapeau éteint :
 * l'app ne l'appelle que drapeau allumé.
 */
@RestController
@RequestMapping("/config")
public class ShoppingConfigController {

    private final ShoppingProperties properties;
    private final ShoppingMerchantCatalog merchantCatalog;

    public ShoppingConfigController(ShoppingProperties properties, ShoppingMerchantCatalog merchantCatalog) {
        this.properties = properties;
        this.merchantCatalog = merchantCatalog;
    }

    @GetMapping("/shopping-enabled")
    public ResponseEntity<Map<String, Object>> get() {
        return ResponseEntity.ok(Map.of(
                "enabled", properties.enabled(),
                "minDaysBeforeDeparture", properties.minDaysBeforeDeparture(),
                "deferralMaxDays", properties.deferralMaxDays(),
                "strayPickupDays", properties.strayPickupDays(),
                "cashAllowed", properties.cashAllowed(),
                "logosEnabled", properties.logosEnabled()));
    }

    @GetMapping("/shopping-merchants")
    public ResponseEntity<ShoppingMerchantsResponse> merchants() {
        return ResponseEntity.ok(new ShoppingMerchantsResponse(merchantCatalog.active()));
    }
}
