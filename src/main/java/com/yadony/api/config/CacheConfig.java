package com.yadony.api.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;

@Configuration
@EnableCaching
public class CacheConfig {

    @Bean
    public CacheManager cacheManager() {
        CaffeineCacheManager manager = new CaffeineCacheManager();

        // recordStats() sur TOUS les caches : c'est ce qui alimente les compteurs
        // Micrometer cache_gets_total{cache=...,result="hit"|"miss"} exposes a Prometheus
        // (Grafana, load-test/README.md « Production gates »). Sans lui, Caffeine laisse
        // hits et misses a zero et le taux de succes affiche est vide. Le cout est
        // quelques LongAdder par cache, negligeable.

        // Default spec: 5-minute TTL, max 500 entries
        manager.setCaffeine(Caffeine.newBuilder()
                .maximumSize(500)
                .expireAfterWrite(5, TimeUnit.MINUTES)
                .recordStats());

        // Per-cache overrides
        // adminAuthz: short-lived (30 s) — auth hot path. Holds one entry per active
        // user, admin or not (the "not admin" answer is cached too), hence the size.
        manager.registerCustomCache("adminAuthz",
                Caffeine.newBuilder()
                        .maximumSize(10_000)
                        .expireAfterWrite(30, TimeUnit.SECONDS)
                        .recordStats()
                        .build());

        // bids-me / traveler-bids-me / negotiations-me: TTL très courte (8 s),
        // sans éviction manuelle exhaustive (seuls accepter, refuser et annuler une
        // demande vident bids-me et traveler-bids-me, cf. BidService, FLUTTER-B9). Ces endpoints "/me" sont tirés en rafale par
        // l'app (tab switch, cold start) et se sont révélés être la première
        // cause de saturation du rate-limit nginx en usage réel. La donnée est
        // bilatérale (expéditeur + voyageur) et mutée par une dizaine de points
        // d'entrée différents : une éviction manuelle exhaustive serait plus
        // fragile (un oubli = cache jamais invalidé) qu'une expiration courte
        // assumée — le client tolère déjà ce délai (throttle 3 s au retour
        // d'onglet, cf. dony_app MainShell/ActivitesHubScreen).
        for (String cacheName : java.util.List.of("bids-me", "traveler-bids-me", "negotiations-me")) {
            manager.registerCustomCache(cacheName,
                    Caffeine.newBuilder()
                            .maximumSize(2000)
                            .expireAfterWrite(8, TimeUnit.SECONDS)
                            .recordStats()
                            .build());
        }

        // platform-settings : une seule entree ("all"), TTL courte de 30 s ET eviction
        // explicite a l'ecriture. Contrairement aux caches "/me" ci-dessus, celui-ci a un
        // point d'ecriture UNIQUE (PUT /admin/settings) : l'eviction exhaustive y est donc
        // fiable, et la TTL n'est qu'un filet en cas d'ecriture faite hors application.
        //
        // ⚠️ registerCustomCache et NON setCacheNames : setCacheNames s'execute apres et fait
        // cacheMap.keySet().retainAll(customCacheNames) — les caches personnalises survivent,
        // mais une entree ajoutee a la liste setCacheNames prendrait le spec par defaut
        // (5 min), pas cette TTL.
        manager.registerCustomCache("platform-settings",
                Caffeine.newBuilder()
                        .maximumSize(1)
                        .expireAfterWrite(30, TimeUnit.SECONDS)
                        .recordStats()
                        .build());

        // maintenance : etat du mode maintenance, lu par MaintenanceFilter a CHAQUE requete
        // de l'API. Une entree, eviction apres chaque ecriture validee (MaintenanceChangedListener) ;
        // la TTL de 10 s n'est qu'un filet si plusieurs instances tournent.
        manager.registerCustomCache("maintenance",
                Caffeine.newBuilder()
                        .maximumSize(1)
                        .expireAfterWrite(10, TimeUnit.SECONDS)
                        .recordStats()
                        .build());

        // admin-notifications : cloche du panel admin (AdminNotificationCache). Files a traiter
        // et dernieres entrees de chaque source, PARTAGEES par tous les administrateurs (le
        // filtrage par permission se fait apres). Chaque panel ouvert tire les compteurs toutes
        // les 30 s : la TTL de 15 s borne la charge a une serie de requetes par quart de minute,
        // quel que soit le nombre d'administrateurs. Onze entrees (10 sources + les files).
        manager.registerCustomCache("admin-notifications",
                Caffeine.newBuilder()
                        .maximumSize(32)
                        .expireAfterWrite(15, TimeUnit.SECONDS)
                        .recordStats()
                        .build());

        // city-search / popular-corridors : referentiel tire a chaque frappe de
        // l'autocompletion des villes et a chaque ouverture des formulaires de
        // publication (CityService / CorridorService). Les villes (GeoNames) ne
        // bougent qu'au rechargement du referentiel : TTL longue. Le classement des
        // corridors evolue a chaque publication mais un retard d'une minute est
        // invisible : TTL courte, sans eviction manuelle. Les cles sont normalisees
        // par les services (casse, espaces, limite bornee) pour que les variantes
        // d'une meme recherche partagent l'entree.
        manager.registerCustomCache("city-search",
                Caffeine.newBuilder()
                        .maximumSize(5000)
                        .expireAfterWrite(30, TimeUnit.MINUTES)
                        .recordStats()
                        .build());
        manager.registerCustomCache("popular-corridors",
                Caffeine.newBuilder()
                        .maximumSize(32)
                        .expireAfterWrite(1, TimeUnit.MINUTES)
                        .recordStats()
                        .build());

        // public-announcements-search : recherche d'annonces ouverte aux visiteurs anonymes
        // (PublicAnnouncementSearchService). Endpoint sans authentification donc exposé aux
        // rafales : la TTL de 60 s borne la charge sur la base, sans éviction manuelle. Fraîcheur
        // réelle : un trajet créé, modifié ou publié apparaît au plus 60 s après (ces écritures
        // purgent announcements-search en dessous) ; un changement qui ne purge pas ce cache
        // interne (5 min) peut mettre jusqu'à 5 min à se voir (doc de story, piège a). La clé est
        // le record de critères normalisés, d'où 2000 entrées au plus. registerCustomCache et NON
        // setCacheNames, cf. l'avertissement de platform-settings plus haut.
        manager.registerCustomCache("public-announcements-search",
                Caffeine.newBuilder()
                        .maximumSize(2000)
                        .expireAfterWrite(60, TimeUnit.SECONDS)
                        .recordStats()
                        .build());

        // commission-grids : liste de TOUTES les grilles de commission non annulees (CommissionGridService).
        // Lue a chaque devis, paiement et ecran de prix ; la grille en vigueur est choisie dans la liste
        // d'apres l'horloge, a chaque appel, donc un changement de grille a sa date ne depend pas du cache.
        // Videe apres chaque ecriture validee ; la TTL de 30 s n'est qu'un filet multi-instances.
        manager.registerCustomCache("commission-grids",
                Caffeine.newBuilder()
                        .maximumSize(1)
                        .expireAfterWrite(30, TimeUnit.SECONDS)
                        .recordStats()
                        .build());

        // reward-settings : conditions du parrainage (RewardSettingsService), une seule entree. Videe apres
        // chaque ecriture validee ; la TTL de 30 s n'est qu'un filet multi-instances. registerCustomCache et
        // NON setCacheNames, cf. l'avertissement de platform-settings plus haut.
        manager.registerCustomCache("reward-settings",
                Caffeine.newBuilder()
                        .maximumSize(1)
                        .expireAfterWrite(30, TimeUnit.SECONDS)
                        .recordStats()
                        .build());

        // wheel-config : reglages versionnes de la roue (WheelConfigService), une entree par section (6).
        // Videe apres chaque ecriture validee ; TTL 30 s = filet multi-instances. registerCustomCache et NON
        // setCacheNames, cf. l'avertissement de platform-settings plus haut.
        manager.registerCustomCache("wheel-config",
                Caffeine.newBuilder()
                        .maximumSize(16)
                        .expireAfterWrite(30, TimeUnit.SECONDS)
                        .recordStats()
                        .build());

        // Standard caches that use the default spec
        manager.setCacheNames(java.util.List.of(
                "announcements-search",
                "estimation-corridor",
                "trips-summary",
                "trips-summary-revenues",
                "trips-summary-kg",
                "exchange-rates"
        ));

        return manager;
    }
}
