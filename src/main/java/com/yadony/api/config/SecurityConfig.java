package com.yadony.api.config;

import com.yadony.api.auth.FirebaseTokenFilter;
import com.yadony.api.common.RequestCorrelationFilter;
import com.yadony.api.maintenance.MaintenanceFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.expression.WebExpressionAuthorizationManager;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.RegexRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.net.URI;
import java.util.List;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private final FirebaseTokenFilter firebaseTokenFilter;
    private final MaintenanceFilter maintenanceFilter;
    private final ObjectMapper objectMapper;

    @Value("${app.cors.allowed-origins:http://localhost:3000,http://localhost:3001}")
    private List<String> allowedOrigins;

    public SecurityConfig(FirebaseTokenFilter firebaseTokenFilter, MaintenanceFilter maintenanceFilter,
                          ObjectMapper objectMapper) {
        this.firebaseTokenFilter = firebaseTokenFilter;
        this.maintenanceFilter = maintenanceFilter;
        this.objectMapper = objectMapper;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(10);
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(allowedOrigins);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        // Idempotency-Key : création de trajet idempotente (TripCreationIdempotency) depuis un navigateur.
        config.setAllowedHeaders(List.of("Authorization", "Content-Type", "X-Internal-Secret", "X-Device-Id",
                "X-Bootstrap-Secret", RequestCorrelationFilter.HEADER, "Idempotency-Key"));
        // Sans exposition explicite, un navigateur (portails admin/pro) ne peut pas lire
        // l'identifiant de corrélation renvoyé par RequestCorrelationFilter, ni, pour l'export
        // DAC7 de l'admin, le nom du fichier imposé par la DGFiP (Content-Disposition), le
        // nombre de voyageurs exclus et l'état du chiffrement, ni le rejeu d'une création de trajet.
        config.setExposedHeaders(List.of(RequestCorrelationFilter.HEADER, "Content-Disposition",
                "X-Dac7-Excluded", "X-Dac7-Encrypted", "X-Dac7-Warnings", "X-Dac7-Run-Id", "Idempotent-Replayed"));
        config.setAllowCredentials(true);
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    /** Forme canonique d'un UUID, telle qu'elle apparaît dans les chemins d'API. */
    private static final String UUID_SEGMENT =
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";

    /**
     * « Authentifié, et pas un invité. »
     *
     * <p>{@code authenticated()} seul ne suffit pas : un token Firebase anonyme est
     * parfaitement authentifié. {@code hasRole('GUEST')} teste l'autorité
     * {@code ROLE_GUEST} ; le préfixe est ajouté par Spring Security et ne doit pas être
     * écrit ici.
     *
     * <p>Une nouvelle instance à chaque appel : ces gestionnaires sont posés une seule
     * fois au démarrage, rien ne justifie de partager un état entre règles.
     */
    private static WebExpressionAuthorizationManager authenticatedNonGuest() {
        return new WebExpressionAuthorizationManager("isAuthenticated() and !hasRole('GUEST')");
    }

    /**
     * Matcher d'un chemin {@code <prefixe>/<uuid>} pour une méthode donnée.
     *
     * <p>{@code prefixRegex} est inséré tel quel dans l'expression régulière : il peut
     * donc contenir un segment libre (par exemple {@code "/favorites/[^/]+"}).
     *
     * <p>{@code RegexRequestMatcher} compare le chemin servlet, auquel la chaîne de
     * requête est concaténée quand elle existe : d'où le {@code (\?.*)?} final, sans
     * lequel la moindre {@code ?page=0} ferait échouer le matcher.
     */
    private static RequestMatcher uuidPath(HttpMethod method, String prefixRegex) {
        return RegexRequestMatcher.regexMatcher(method, "^" + prefixRegex + "/" + UUID_SEGMENT + "(\\?.*)?$");
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(session ->
                session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                // Exception au permitAll sur /auth/** ci-dessous, déclarée AVANT lui car
                // Spring Security applique la première règle qui matche. Cet endpoint
                // MUTE le compte (il y rattache une adresse) : l'authentification doit
                // être portée par la chaîne de sécurité, pas par une garde écrite dans
                // le controller, qu'un refactor pourrait retirer sans aucun signal.
                //
                // `authenticatedNonGuest()` et non `authenticated()` : ces règles sont
                // déclarées AVANT la règle invité, donc un ROLE_GUEST les satisferait et
                // atteindrait des endpoints d'écriture hors liste blanche. Inoffensif tant
                // qu'un invité n'a pas de ligne `users`, mais ce serait un rattachement
                // d'identité — ou une mutation de profil — ouvert au visiteur dès que
                // cette ligne existe (matérialisation paresseuse au premier favori).
                //
                // Surtout PAS une liste de rôles ici : ces endpoints doivent rester
                // joignables par un compte authentifié encore sans rôle, c'est
                // exactement le tunnel d'inscription qu'ils servent.
                .requestMatchers("/auth/email-otp/attach").access(authenticatedNonGuest())
                .requestMatchers("/auth/sms-otp/attach").access(authenticatedNonGuest())
                // Déclaration d'un numéro sans SMS (pays bloqués) : écrit sur la ligne `users`
                // réelle, donc jamais un invité (même motif que attach).
                .requestMatchers("/auth/sms-otp/declare").access(authenticatedNonGuest())
                // Même motif : mutent une ligne `users` réelle (adresse de résidence,
                // indicateur d'onboarding). Un invité matérialisé par un favori pourrait
                // sinon écrire sur sa propre ligne invitée, promise à la purge.
                .requestMatchers("/auth/me/residence-address").access(authenticatedNonGuest())
                .requestMatchers("/auth/me/onboarding-seen").access(authenticatedNonGuest())
                // Identifiant public : lecture de disponibilité et changement, comptes réels seulement.
                .requestMatchers("/auth/me/username", "/auth/me/username/availability")
                        .access(authenticatedNonGuest())
                // Acceptation des engagements de publication : écrit sur la ligne `users`
                // et dans audit_log (preuve légale). Un invité ne publie pas.
                .requestMatchers("/auth/me/publish-commitments").access(authenticatedNonGuest())
                // Demande de remboursement du solde avant suppression du compte : déplace de
                // l'argent. Même motif, et un invité n'a pas de solde.
                .requestMatchers("/auth/me/wallet-refund-request").access(authenticatedNonGuest())
                // Réclamation des données d'une session anonyme : mute deux comptes (les
                // favoris changent de propriétaire, la ligne invitée est supprimée). Même
                // motif que les règles ci-dessus, et même emplacement obligatoire, AVANT
                // le permitAll sur /auth/**.
                //
                // `authenticatedNonGuest()` : l'appelant doit être un VRAI compte. Un invité
                // qui atteindrait cet endpoint pourrait, en présentant le jeton anonyme d'un
                // autre visiteur, s'approprier ses favoris sans jamais s'inscrire.
                .requestMatchers(HttpMethod.POST, "/auth/guest/claim").access(authenticatedNonGuest())
                .requestMatchers(
                    "/auth/**",
                    "/actuator/health",
                    "/actuator/info",
                    // /actuator/prometheus is scraped by the internal monitoring stack
                    // (Prometheus/Alloy) over the private Docker network `yadony_internal`.
                    // It is NOT publicly exposed: the API port 8080 is never published to
                    // the host, and Nginx returns 404 for /api/v1/actuator/* (except health).
                    // permitAll here only enables the internal scrape; network-level
                    // isolation (no host port + Nginx edge block) prevents public access.
                    "/actuator/prometheus",
                    "/config/**",
                    "/kyc/webhook",
                    "/kyc/webhook/didit",
                    "/payments/webhook",
                    "/payments/stripe/webhook",
                    "/billing/webhook",
                    "/ratings/recipient",
                    "/ratings/user/**",
                    // /tracking/search n'est PAS public : il expose le statut du colis et
                    // les instructions de retrait (adresse physique du voyageur). Il exige
                    // une authentification et le service vérifie que l'appelant est
                    // l'expéditeur ou le voyageur du colis. Le destinataire, lui, passe par
                    // /tracking/public/** qui s'authentifie par le token de suivi.
                    "/tracking/public/**",
                    // Page publique du QR collé sur le colis (scan hors app). Un seul segment
                    // `*` : /tracking/{id}/qr-code et le reste de /tracking restent authentifiés.
                    "/tracking/*/scan",
                    "/v3/api-docs/**",
                    "/swagger-ui/**",
                    "/swagger-ui.html",
                    "/dev/**",
                    // Internal messaging notify: kept in permitAll because the caller (Firebase Functions)
                    // does not carry a Firebase user token. Security is enforced at the controller level
                    // via constant-time comparison of X-Internal-Secret header (option b from the fix spec).
                    "/internal/messaging/notify",
                    // Stripe redirige ici après onboarding — pas de token Firebase (browser Stripe)
                    "/payments/onboarding/return",
                    "/payments/onboarding/refresh",
                    // Bouton de l'e-mail de relance Stripe Connect, ouvert dans un navigateur.
                    // Sécurité = jeton HMAC signé vérifié dans StripeOnboardingResumeController.
                    "/payments/onboarding/resume",
                    "/payments/onboarding/resume/done",
                    // Callbacks pawaPay : pas de token Firebase (serveur à serveur). Sécurité =
                    // signature RFC 9421 vérifiée dans PawapayCallbackController, obligatoire en prod.
                    "/pawapay/callbacks/**",
                    // Retour Wave après autorisation : simple redirection vers le deep link.
                    "/pawapay/return/**",
                    // Public traveler profile: list active/full announcements without auth
                    "/travelers/*/announcements",
                    // Public shareable traveler profile (minimal, no-auth)
                    "/public/**",
                    // Alias court de /public/annonce/{id}, pensé pour l'URL visible par le
                    // public (yadony.com/annonce/{id} plutôt que .../api/v1/public/annonce/{id}).
                    // Même donnée, même contrôleur, aucune capacité nouvelle : c'est un
                    // deuxième chemin vers la page déjà couverte par /public/** ci-dessus.
                    "/annonce/**",
                    // Alias court de /public/demande/{id} (page publique d'une demande de
                    // colis), même mécanisme et même contrôleur unique que /annonce/** :
                    // voir PublicPackageRequestPageController. /public/demande/** est déjà
                    // couvert par /public/** ci-dessus.
                    "/demande/**",
                    // Page publique d'un lien d'invitation d'une société (InviteLinkPageController) :
                    // un seul segment, HTML seulement. L'aperçu et l'acceptation par le jeton
                    // (/company/invite-links/by-token/**) restent authentifiés.
                    "/i/*",
                    // Page publique de suivi d'un colis hors Yadony (ExternalParcelPageController) :
                    // un seul segment, HTML seulement, accès par le jeton du lien partagé.
                    "/c/*",
                    // Admin bootstrap: initial configuration without auth
                    "/admin/bootstrap",
                    // Sentry webhook: no Firebase token (server-to-server call). Security is
                    // enforced via HMAC signature verification in AdminSentryWebhookController.
                    "/admin/sentry-webhook",
                    // Webhook Stream Video (appels audio) : appel serveur à serveur, sans jeton
                    // Firebase. Authentifié par signature HMAC dans StreamWebhookController.
                    "/calls/webhook",
                    // Avis de livraison WhatsApp (Meta), serveur à serveur. Authentifié par signature
                    // HMAC, ou par le jeton de vérification en GET, dans WhatsAppWebhookController.
                    "/notifications/whatsapp/webhook"
                ).permitAll()
                // Modals vidéo : la liste est publique, le visiteur sans compte voit aussi la
                // vidéo de présentation. Jeton facultatif : FirebaseTokenFilter tourne sur toutes
                // les routes et pose l'appelant quand un jeton valide est présent, la liste est
                // alors filtrée selon ses réponses. GET seulement : l'envoi des réponses
                // (POST /video-modals/{id}/events) reste sur la règle finale, vrai compte exigé.
                .requestMatchers(HttpMethod.GET, "/video-modals/eligible").permitAll()
                // ── Invités (session Firebase anonyme) ──────────────────────────────
                // Modèle FERMÉ PAR DÉFAUT : on énumère ce qu'un invité peut faire, et
                // tout le reste lui est refusé par la dernière règle. Un contrôleur
                // ajouté demain sans y penser est donc inaccessible aux invités, au
                // lieu de leur être ouvert : l'oubli devient sûr.
                //
                // NE JAMAIS remplacer ceci par des @PreAuthorize sur les contrôleurs
                // d'engagement : ce serait revenir à un modèle ouvert par défaut.
                //
                // Ces chemins sont volontairement laissés en `authenticated()` et non en
                // `hasAnyRole("GUEST", "SENDER", ...)`. Ils étaient déjà joignables par
                // tout authentifié ; les réécrire en liste de rôles fermerait la
                // recherche aux comptes à autorités vides, c'est-à-dire au tunnel
                // d'inscription. La liste blanche ouvre aux invités, elle ne doit rien
                // fermer à personne. Le tri fin par rôle reste porté par les
                // @PreAuthorize de chaque méthode, inchangés hormis l'ajout de 'GUEST'.
                //
                // Les chemins portant un identifiant sont décrits par une expression
                // régulière et non par un joker `*`. Un joker ouvrirait aussi tous les
                // chemins frères ajoutés plus tard sous le même préfixe
                // (`/announcements/export`, `/favorites/bulk/import`…), ce qui
                // contredirait frontalement la promesse « l'oubli devient sûr ». Exiger
                // la forme d'un UUID fait qu'un segment nommé ne matche jamais, et
                // retombe donc sur la règle finale, c'est-à-dire fermé.
                //
                // Les alertes corridor sont volontairement ABSENTES de cette liste.
                // Décision produit : si une action exige un rôle, l'invité ne la fait
                // pas. `AlertService.validateDirection` n'est pas une barrière de
                // permission mais un contrôle sémantique — SENDER_WANTS_TRIPS exige
                // SENDER, TRAVELER_WANTS_PACKAGES exige TRAVELER — et un invité n'étant
                // ni l'un ni l'autre, aucune direction ne lui convient. Les favoris
                // restent ouverts : leur contrôle de rôle ne signifiait que « sois un
                // vrai compte », l'action elle-même ne dépend d'aucun rôle.
                // Billets d'avion : un visiteur peut chercher, voir les bons plans et réserver
                // chez le partenaire sans compte (décision produit). Rien n'est enregistré à
                // son nom (voir FlightUsers). Les alertes prix (/me/flight-alerts) restent
                // réservées aux vrais comptes : elles supposent une identité et un push.
                .requestMatchers(HttpMethod.GET,
                    "/flights/search",
                    "/flights/places",
                    "/flights/deals",
                    "/flights/defaults"
                ).authenticated()
                .requestMatchers(HttpMethod.POST, "/flights/clicks").authenticated()
                .requestMatchers(HttpMethod.GET,
                    "/announcements",
                    "/package-requests",
                    "/favorites/ids",
                    "/favorites/trips",
                    "/favorites/package-requests",
                    // Suggestions de villes du filtre des trajets : référentiel public en
                    // lecture seule. Le @PreAuthorize de CityController.search ajoute GUEST ;
                    // /cities/corridors/popular reste fermé aux invités (règle finale).
                    "/cities/search",
                    // Recherche de personnes par leur nom (champ de la recherche) : même ouverture
                    // que la recherche de trajets et celle de colis. Les @PreAuthorize de
                    // TravelerSearchController et PackageRequestAuthorSearchController ajoutent GUEST.
                    "/travelers/search",
                    "/package-requests/authors/search"
                ).authenticated()
                .requestMatchers(uuidPath(HttpMethod.GET, "/announcements"))
                    .authenticated()
                .requestMatchers(uuidPath(HttpMethod.GET, "/package-requests"))
                    .authenticated()
                // L'ajout d'un favori est un PUT (toggle-on), pas un POST. Le segment
                // de type reste libre : il est validé en 400 par FavoriteTargetType.
                .requestMatchers(uuidPath(HttpMethod.PUT, "/favorites/[^/]+"))
                    .authenticated()
                .requestMatchers(uuidPath(HttpMethod.DELETE, "/favorites/[^/]+"))
                    .authenticated()
                // Tout le reste : authentifié ET non-invité. C'est cette règle, et elle
                // seule, qui rend l'oubli sûr : un contrôleur ajouté demain sans y penser
                // est fermé aux invités d'office.
                .anyRequest().access(authenticatedNonGuest())
            )
            .addFilterBefore(firebaseTokenFilter, UsernamePasswordAuthenticationFilter.class)
            // Mode maintenance : après l'authentification, pour laisser passer les
            // administrateurs et les comptes exemptés (voir MaintenanceFilter). Même
            // ancre que FirebaseTokenFilter, déclaré juste avant : à ordre égal, la
            // chaîne garde l'ordre d'ajout. Pas addFilterAfter(…, FirebaseTokenFilter.class) :
            // un FirebaseTokenFilter remplacé par un mock (contexte E2E) n'a pas d'ordre
            // enregistré et la chaîne refuse de démarrer.
            .addFilterBefore(maintenanceFilter, UsernamePasswordAuthenticationFilter.class)
            .exceptionHandling(ex -> ex
                // 401 — missing or invalid token
                .authenticationEntryPoint((request, response, authException) -> {
                    ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                            HttpStatus.UNAUTHORIZED, "Authentication required");
                    problem.setType(URI.create("https://yadony.app/errors/unauthorized"));
                    problem.setTitle("Unauthorized");

                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                    objectMapper.writeValue(response.getWriter(), problem);
                })
                // 403 — authenticated but not enough permissions
                .accessDeniedHandler((request, response, accessDeniedException) -> {
                    ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                            HttpStatus.FORBIDDEN, "Access denied");
                    problem.setType(URI.create("https://yadony.app/errors/forbidden"));
                    problem.setTitle("Forbidden");

                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                    objectMapper.writeValue(response.getWriter(), problem);
                })
            );

        return http.build();
    }
}
