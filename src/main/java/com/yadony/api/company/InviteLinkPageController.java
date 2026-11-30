package com.yadony.api.company;

import com.yadony.api.company.dto.InviteLinkPreview;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

import java.util.Locale;
import java.util.Optional;

/**
 * Page publique d'un lien d'invitation ouvert hors de l'app (écrans 21 et 25), sans compte ({@code permitAll} sur
 * {@code /i/*} dans {@code SecurityConfig}). Lien valide : nom de la société, rôle proposé, magasin, boutons des
 * stores. Lien invalide (inconnu, expiré, utilisé, révoqué) ou drapeau éteint : une seule page générique, statut 410,
 * rien sur la société. Le jeton n'est jamais recopié dans la page ; tout texte dynamique passe par {@code th:text}
 * (échappé). Ni indexation ni cache ni référent : l'URL donne accès au lien.
 */
@Controller
public class InviteLinkPageController {

    private static final String VIEW = "invite/link";

    private final InviteLinkService service;
    private final CompanyProperties properties;
    private final MessageSource messages;
    private final String storeIos;
    private final String storeAndroid;

    public InviteLinkPageController(InviteLinkService service, CompanyProperties properties, MessageSource messages,
                                    @Value("${app.store.ios:}") String storeIos,
                                    @Value("${app.store.android:}") String storeAndroid) {
        this.service = service;
        this.properties = properties;
        this.messages = messages;
        this.storeIos = storeIos;
        this.storeAndroid = storeAndroid;
    }

    @GetMapping("/i/{token}")
    public String page(@PathVariable String token, Model model, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Robots-Tag", "noindex, nofollow");
        response.setHeader("Referrer-Policy", "no-referrer");
        Optional<InviteLinkPreview> preview = properties.storesEnabled() ? service.findPreview(token) : Optional.empty();
        model.addAttribute("valid", preview.isPresent());
        preview.ifPresent(p -> {
            model.addAttribute("companyName", p.companyName());
            model.addAttribute("roleLabel", messages.getMessage(
                    p.role() == CompanyMemberRole.STOREKEEPER ? "invite.page.role.storekeeper" : "invite.page.role.traveler",
                    null, Locale.FRENCH));
            model.addAttribute("storeName", p.storeName());
        });
        if (preview.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_GONE);
        }
        model.addAttribute("storeIos", blankToNull(storeIos));
        model.addAttribute("storeAndroid", blankToNull(storeAndroid));
        return VIEW;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
