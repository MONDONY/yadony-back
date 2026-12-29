package com.yadony.api.assistant.kb;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeBaseFichesTest {

    /**
     * Le seuil de production, lu dans application.yml : le test ne dérive pas si on le règle. Mesures du
     * 16/10 sur les vraies fiches : questions complètes 16 à 30 ; mots seuls 8,7 à 13 ; hors-sujet
     * écartés au plus 6,1 ; hors-sujet qui passent encore 6,9 à 11,6 (ex. « meilleur téléphone » 10,1).
     */
    private static double productionMinScore() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        return Double.parseDouble(yaml.getObject().getProperty("yadony.assistant.min-score"));
    }

    private static KnowledgeBase productionKb() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        return new KnowledgeBase(corpus, productionMinScore());
    }

    private static String firstHit(KnowledgeBase kb, String locale, String question) {
        List<KbHit> hits = kb.search(locale, question, null, 4);
        assertThat(hits).as("fiches pour « %s »", question).isNotEmpty();
        return hits.get(0).article().id();
    }

    /**
     * L'écran d'accueil s'ouvre avec son explication : il ne doit pas porter le bouton « Mes alertes »,
     * que son texte ne mentionne pas. Le bouton vient de la fiche alertes-trajets, quand l'utilisateur pose la
     * question suggérée.
     */
    @Test
    void ecranAccueilNaPlusDeRoute_etLeBoutonAlertesVientDeAlertesTrajets() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        KnowledgeBase kb = productionKb();
        for (String locale : List.of("fr", "en")) {
            KbArticle accueil = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("ecran-accueil")).findFirst().orElseThrow();
            assertThat(accueil.routes()).as(locale).isEmpty();
            assertThat(accueil.screens()).as(locale).containsExactly("/home");
            KbArticle alertes = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("alertes-trajets")).findFirst().orElseThrow();
            assertThat(alertes.routes()).as(locale).extracting(KbRoute::path).containsExactly("/corridor-alerts");
            KbArticle activites = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("ecran-activites")).findFirst().orElseThrow();
            assertThat(activites.routes()).as(locale).extracting(KbRoute::path).contains("/corridor-alerts");
            assertThat(kb.screen(locale, "/home")).as(locale).map(KbArticle::id).contains("ecran-accueil");
        }
        assertThat(kb.routeWhitelist()).contains("/corridor-alerts");
        assertThat(firstHit(kb, "fr", "Comment être prévenu d'un nouveau trajet ?")).isEqualTo("alertes-trajets");
        assertThat(firstHit(kb, "en", "How do I get notified of a new trip?")).isEqualTo("alertes-trajets");
    }

    /**
     * Nouvel accueil (test A/B « accueil-nouvelle-experience ») : la liste ouverte par « Voir tout » a sa
     * propre explication, et la fiche des trajets répétés décrit le bandeau « Aussi les » et ses départs.
     */
    @Test
    void nouvelAccueil_listeExpliquee_etBandeauAussiLesDecrit() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        KnowledgeBase kb = productionKb();
        for (String locale : List.of("fr", "en")) {
            assertThat(kb.screen(locale, "/home/recherche")).as(locale).map(KbArticle::id)
                    .contains("ecran-liste-trajets");
            KbArticle repetes = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("trajets-repetes-recherche")).findFirst().orElseThrow();
            assertThat(repetes.body()).as(locale).contains(locale.equals("fr") ? "Aussi les" : "Also on");
        }
    }

    @Test
    void lesFichesDuDepotSontValides() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        assertThat(corpus.articles("fr")).hasSizeGreaterThanOrEqualTo(50);
        assertThat(corpus.articles("en")).hasSameSizeAs(corpus.articles("fr"));
    }

    @Test
    void codeDeBienvenueParrainage_existeEnFrEtEn_etNAjouteQueDesRoutesConnues() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("code-bienvenue-parrainage")).findFirst().orElseThrow();
            assertThat(fiche.routes()).as(locale).extracting(KbRoute::path)
                    .containsExactly("/profile/referral", "/parcels/send-intro");
            assertThat(fiche.body()).as(locale).contains("AMINA05");
        }
    }

    @Test
    void fichesParrainage_neFigentAucunPourcentageNiMontant_etRenvoientALEcranParrainage() {
        // Montants, pourcentages et durées se règlent dans l'admin : une fiche qui les écrit en dur devient fausse.
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        for (String locale : List.of("fr", "en")) {
            for (String id : List.of("parrainage", "code-bienvenue-parrainage", "ecran-parrainage")) {
                KbArticle fiche = corpus.articles(locale).stream()
                        .filter(a -> a.id().equals(id)).findFirst().orElseThrow();
                String text = fiche.title() + "\n" + fiche.keywords() + "\n" + fiche.body();
                assertThat(text).as(locale + "/" + id)
                        .doesNotContainPattern("\\d\\s?%")
                        .doesNotContainPattern("\\d\\s?(€|EUR)")
                        .doesNotContainPattern("\\d+\\s?(mois|months)");
            }
        }
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("parrainage")).findFirst().orElseThrow();
            assertThat(fiche.body()).as(locale).containsAnyOf("l'écran Parrainage", "Referral screen");
        }
        // Le code de bienvenue : ni l'écran ni la notification n'affichent sa date de fin, la fiche ne la promet pas.
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("code-bienvenue-parrainage")).findFirst().orElseThrow();
            assertThat(fiche.body()).as(locale).containsAnyOf("sans trop attendre", "without waiting too long")
                    .doesNotContain("affichées dans l'écran Parrainage", "shown on the Referral screen");
        }
    }

    @Test
    void colisHorsYadony_existeEnFrEtEn_avecLesRoutesDeLApp_etLesParcoursDeLApp() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        // Parcours de l'app (lot 2) : rattachement par le numéro saisi dans Suivi ou par le bouton de la page du lien
        // (pas de bouton « Ajouter à mes colis »), retour et annulation depuis la fiche du colis.
        Map<String, List<String>> sentences = Map.of(
                "fr", List.of(
                        "ils saisissent le numéro DON-… dans Suivi, « Suivre un colis », ou touchent « Ouvrir dans Yadony » sur la page du lien",
                        "le voyageur peut aussi le rendre à l'expéditeur, ou l'annuler avant le départ (les kilos reviennent)"),
                "en", List.of(
                        "they enter the DON-… number in Tracking, \"Track a parcel\", or tap \"Open in Yadony\" on the link's page",
                        "the traveler can also return it to the sender, or cancel it before departure (the kilos come back)"));
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("colis-hors-yadony")).findFirst().orElseThrow();
            // Routes statiques de l'app (liste blanche des boutons « Y aller »), déjà portées par d'autres fiches.
            assertThat(fiche.routes()).as(locale).extracting(KbRoute::path).containsExactly("/tracking", "/envois");
            assertThat(fiche.body()).as(locale).contains(sentences.get(locale));
            assertThat(fiche.body()).as(locale).doesNotContain("Ajouter à mes colis", "Add to my parcels");
        }
    }

    @Test
    void guichetMagasin_existeEnFrEtEn_sansRouteDApp_avecLesLibellesDuPortail() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        // Guichet du portail Yadony Pro (lot 3d) : page web, aucune route de l'app mobile pour « Y aller ».
        Map<String, List<String>> labels = Map.of(
                "fr", List.of("« Colis reçu »", "« Remis au voyageur »", "« Arrivé au magasin »", "« Colis livré »",
                        "« Remettre les N colis »", "« Colis introuvable »", "Yadony n'envoie rien"),
                "en", List.of("\"Parcel received\"", "\"Handed to the traveler\"", "\"Arrived at the store\"",
                        "\"Parcel delivered\"", "\"Hand over the N parcels\"", "\"Parcel not found\"",
                        "Yadony sends nothing"));
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("guichet-magasin")).findFirst().orElseThrow();
            assertThat(fiche.routes()).as(locale).isEmpty();
            assertThat(fiche.body()).as(locale).contains(labels.get(locale));
        }
    }

    @Test
    void lesQuestionsFrequentesTrouventUneFiche() {
        KnowledgeBase kb = productionKb();
        assertThat(kb.search("fr", "Comment envoyer un colis ?", null, 4)).isNotEmpty();
        assertThat(kb.search("fr", "Comment proposer un trajet ?", null, 4)).isNotEmpty();
        assertThat(kb.search("fr", "Quand le voyageur est-il payé ?", null, 4)).isNotEmpty();
        assertThat(kb.search("fr", "Comment vérifier mon identité ?", null, 4)).isNotEmpty();
        assertThat(kb.search("fr", "Où je change mon numéro ?", null, 4)).first()
                .extracting(h -> h.article().id()).isEqualTo("changer-numero");
        assertThat(kb.search("en", "How do I send a parcel?", null, 4)).isNotEmpty();
    }

    @Test
    void chaqueFicheFrExisteEnAnglaisAvecLesMemesRoutes() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        Map<String, List<String>> frRoutes = cheminsParId(corpus.articles("fr"));
        Map<String, List<String>> enRoutes = cheminsParId(corpus.articles("en"));
        assertThat(enRoutes.keySet()).isEqualTo(frRoutes.keySet());
        frRoutes.forEach((id, chemins) ->
                assertThat(enRoutes.get(id)).as("routes de la fiche %s", id).containsExactlyInAnyOrderElementsOf(chemins));
    }

    @Test
    void lesNouvellesFichesSontPresentesEnFrancaisEtEnAnglais() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        for (String locale : List.of("fr", "en")) {
            assertThat(corpus.articles(locale)).extracting(KbArticle::id)
                    .contains("securite-paiements", "donnees-personnelles", "douane", "villes-desservies");
        }
    }

    @Test
    void laFicheStatutVoyageurExisteEnFrancaisEtEnAnglaisAvecLaRouteGpProSansEcran() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(x -> x.id().equals("statut-voyageur")).findFirst().orElseThrow();
            assertThat(fiche.routes()).as(locale).extracting(KbRoute::path).containsExactly("/profile/gp-pro");
            assertThat(fiche.screens()).as(locale).isEmpty();
            assertThat(fiche.body().length()).as(locale).isBetween(200, 2000);
            assertThat(fiche.body()).doesNotContain("\u2014");
        }
    }

    @Test
    void redevenirParticulier_listeBlancheContientGpPro_memeIdFrEn_etFicheLaPlusPertinente() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        assertThat(corpus.articles("en")).extracting(KbArticle::id)
                .containsExactlyInAnyOrderElementsOf(corpus.articles("fr").stream().map(KbArticle::id).toList());
        KnowledgeBase kb = productionKb();
        assertThat(kb.routeWhitelist()).contains("/profile/gp-pro");
        for (String question : List.of("Comment redevenir particulier ?", "Comment quitter GP Pro ?")) {
            List<KbHit> hits = kb.search("fr", question, null, 4);
            assertThat(hits).as(question).isNotEmpty();
            assertThat(hits).as(question).anySatisfy(h -> assertThat(h.article().id()).isEqualTo("statut-voyageur"));
            assertThat(hits.get(0).article().routes()).as(question).extracting(KbRoute::path).contains("/profile/gp-pro");
        }
        List<KbHit> en = kb.search("en", "How do I become an individual again?", null, 4);
        assertThat(en).isNotEmpty();
        assertThat(en.get(0).article().routes()).extracting(KbRoute::path).contains("/profile/gp-pro");
    }

    @Test
    void laLimiteMensuelle_precise_queLesBrouillonsRestentEnregistrables() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        for (String id : List.of("statut-voyageur")) {
            String fr = corpus.articles("fr").stream().filter(x -> x.id().equals(id)).findFirst().orElseThrow().body();
            String en = corpus.articles("en").stream().filter(x -> x.id().equals(id)).findFirst().orElseThrow().body();
            assertThat(fr).as("fr/" + id).contains("brouillon").contains("Publier").doesNotContain("\u2014");
            assertThat(en).as("en/" + id).containsIgnoringCase("draft").contains("Publish").doesNotContain("\u2014");
        }
    }

    @Test
    void lesFichesTouchees_parLeStatutVoyageur_restentSousLeursLimites() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        for (String locale : List.of("fr", "en")) {
            for (String id : List.of("gp-pro", "proposer-trajet", "ecran-modifier-profil")) {
                KbArticle fiche = corpus.articles(locale).stream()
                        .filter(x -> x.id().equals(id)).findFirst().orElseThrow();
                assertThat(fiche.body().length()).as(locale + "/" + id)
                        .isLessThanOrEqualTo(fiche.screens().isEmpty() ? 2000 : 600);
                assertThat(fiche.body().toLowerCase()).as(locale + "/" + id)
                        .containsAnyOf("particulier", "individual");
            }
        }
    }

    @Test
    void laFicheStatutVoyageurExpliqueGpProLaLimiteMensuelleEtLaSortieEnUnClic() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        String fr = corpus.articles("fr").stream().filter(x -> x.id().equals("statut-voyageur"))
                .findFirst().orElseThrow().body();
        assertThat(fr).contains("GP Pro", "limite", "Redevenir particulier", "Plus tard", "validé par l'équipe");
        String en = corpus.articles("en").stream().filter(x -> x.id().equals("statut-voyageur"))
                .findFirst().orElseThrow().body();
        assertThat(en).contains("GP Pro", "limit", "Become an individual again", "Later", "validated by the Yadony team");
        // L'ancienne promesse (déclaration libre de professionnel, interrupteur obligatoire) a disparu.
        assertThat(fr).doesNotContain("Yadony peut rendre cette déclaration obligatoire");
        assertThat(en).doesNotContain("can make this declaration mandatory");
    }

    @Test
    void laFicheStatutVoyageurExpliqueLaQuestionConfirmezVotreStatut_sansBlocage() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        KbArticle fr = corpus.articles("fr").stream().filter(x -> x.id().equals("statut-voyageur"))
                .findFirst().orElseThrow();
        KbArticle en = corpus.articles("en").stream().filter(x -> x.id().equals("statut-voyageur"))
                .findFirst().orElseThrow();
        assertThat(fr.body()).contains("Confirmez votre statut", "Rien n'est bloqué", "plus de 4 trajets dans le mois civil");
        assertThat(fr.body()).doesNotContain("souvent avec des colis");
        assertThat(en.body()).contains("Confirm your status", "Nothing is blocked", "more than 4 trips in a calendar month");
        assertThat(en.body()).doesNotContain("often travel with parcels");
        assertThat(fr.body().length()).isLessThanOrEqualTo(2000);
        assertThat(en.body().length()).isLessThanOrEqualTo(2000);
    }

    @Test
    void laFicheInformationsFiscales_memeIdFrEn_routeTaxInfo_jamaisBloquante() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(x -> x.id().equals("informations-fiscales")).findFirst().orElseThrow();
            assertThat(fiche.routes()).as(locale).extracting(KbRoute::path).containsExactly("/profile/tax-info");
            assertThat(fiche.body().length()).as(locale).isBetween(200, 2000);
            assertThat(fiche.body()).doesNotContain("\u2014").contains("DAC7");
        }
        String fr = corpus.articles("fr").stream().filter(x -> x.id().equals("informations-fiscales"))
                .findFirst().orElseThrow().body();
        String en = corpus.articles("en").stream().filter(x -> x.id().equals("informations-fiscales"))
                .findFirst().orElseThrow().body();
        // Prudence : l'écran n'existe qu'avec le lot 3d de l'app, et rien n'est jamais obligatoire pour agir.
        assertThat(fr).contains("Si cette fonction est disponible", "Rien n'est bloqué", "deux rappels");
        assertThat(en).contains("If this feature is available", "Nothing is blocked", "two reminders");
        // Collecte ciblée (11/11/2026) : plus de condition « déjà payé », seul le pays si inconnu, seulement ce qui
        // manque, NIF français à 13 chiffres, lieu de naissance seulement sans NIF.
        assertThat(fr).doesNotContain("déjà été payé").doesNotContain("jamais redemandés")
                .contains("seul ce pays", "seulement ce qui manque", "13 chiffres", "lieu de naissance",
                        "Ce n'est plus mon adresse");
        assertThat(en).doesNotContain("already been paid").doesNotContain("never asked again")
                .contains("only that country", "only what is missing", "13 digits", "place of birth",
                        "This is no longer my address");
    }

    @Test
    void laFicheGpProNeSeContredisPasSurLaLimiteDeTrajets() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        String fr = corpus.articles("fr").stream().filter(x -> x.id().equals("gp-pro")).findFirst().orElseThrow().body();
        String en = corpus.articles("en").stream().filter(x -> x.id().equals("gp-pro")).findFirst().orElseThrow().body();
        assertThat(fr).doesNotContain("annonces en plus").contains("n'a pas de limite de trajets par mois");
        assertThat(en).doesNotContain("extra listings").contains("no monthly trip limit");
        assertThat(fr.length()).isLessThanOrEqualTo(2000);
        assertThat(en.length()).isLessThanOrEqualTo(2000);
    }

    @Test
    void lesQuestionsSurLaLimiteEtLaSortieGpProTrouventLaFicheStatutVoyageur() {
        KnowledgeBase kb = productionKb();
        assertThat(firstHit(kb, "fr", "Comment redevenir particulier ?")).isEqualTo("statut-voyageur");
        // La fiche dédiée « limite-mensuelle-trajets » (retest R2) peut passer en tête sur cette question ;
        // statut-voyageur, qui explique le statut et la sortie vers GP Pro, reste juste derrière.
        assertThat(kb.search("fr", "Pourquoi j'ai une limite de trajets par mois ?", null, 2))
                .extracting(h -> h.article().id())
                .containsExactlyInAnyOrder("statut-voyageur", "limite-mensuelle-trajets");
        assertThat(firstHit(kb, "en", "How do I become an individual again?")).isEqualTo("statut-voyageur");
        assertThat(kb.search("en", "Why is there a monthly trip limit?", null, 2))
                .extracting(h -> h.article().id())
                .containsExactlyInAnyOrder("statut-voyageur", "limite-mensuelle-trajets");
    }

    @Test
    void laQuestionSurLeStatutTrouveLaFicheStatutVoyageur() {
        KnowledgeBase kb = productionKb();
        assertThat(firstHit(kb, "fr", "Que change le statut particulier pour l'expéditeur ?"))
                .isEqualTo("statut-voyageur");
        assertThat(firstHit(kb, "fr", "Voyager en tant que particulier ou professionnel ?"))
                .isEqualTo("statut-voyageur");
        assertThat(firstHit(kb, "en", "Traveling as an individual or as a professional?"))
                .isEqualTo("statut-voyageur");
    }

    @Test
    void lesQuestionsReellesTrouventLeurFicheEnTete() {
        KnowledgeBase kb = productionKb();
        Map<String, String> fr = new LinkedHashMap<>();
        fr.put("Comment changer mon numéro ?", "changer-numero");
        fr.put("Quand le voyageur est-il payé ?", "quand-paye-voyageur");
        fr.put("Comment annuler mon trajet ?", "annuler-trajet");
        fr.put("Comment vérifier mon identité ?", "verifier-identite");
        fr.put("Comment ouvrir un litige ?", "ouvrir-litige");
        fr.put("Comment supprimer mon compte ?", "supprimer-compte");
        fr.put("Le destinataire est absent, que faire ?", "destinataire-absent");
        fr.put("Comment recharger mon solde ?", "recharger-solde");
        fr.put("Quelle est la commission de Yadony ?", "commission");
        fr.put("Comment scanner le QR code du colis ?", "scanner-qr");
        fr.forEach((question, id) -> assertThat(firstHit(kb, "fr", question)).as(question).isEqualTo(id));

        Map<String, String> en = new LinkedHashMap<>();
        en.put("How do I change my phone number?", "changer-numero");
        en.put("When is the traveler paid?", "quand-paye-voyageur");
        en.put("How do I cancel my trip?", "annuler-trajet");
        en.put("How do I verify my identity?", "verifier-identite");
        en.forEach((question, id) -> assertThat(firstHit(kb, "en", question)).as(question).isEqualTo(id));
    }

    @Test
    void lesQuestionsDesNouvellesFichesTrouventLaBonneFiche() {
        KnowledgeBase kb = productionKb();
        assertThat(firstHit(kb, "fr", "Quelles villes sont desservies ?")).isEqualTo("villes-desservies");
        assertThat(firstHit(kb, "fr", "Faut-il déclarer le colis à la douane ?")).isEqualTo("douane");
        assertThat(firstHit(kb, "fr", "Mes données sont-elles revendues ?")).isEqualTo("donnees-personnelles");
        assertThat(firstHit(kb, "fr", "Le paiement par carte est-il sécurisé ?")).isEqualTo("securite-paiements");
        assertThat(firstHit(kb, "en", "Which cities are served?")).isEqualTo("villes-desservies");
        assertThat(firstHit(kb, "en", "Do I need to declare the parcel to customs?")).isEqualTo("douane");
        assertThat(firstHit(kb, "en", "Is my data sold?")).isEqualTo("donnees-personnelles");
        assertThat(firstHit(kb, "en", "Is card payment secure?")).isEqualTo("securite-paiements");
    }

    /** Une question proposée sous l'explication d'un écran ne doit jamais aboutir à « je n'ai pas trouvé ». */
    @Test
    void chaqueQuestionDEcranTrouveUneFiche() {
        KnowledgeBase kb = productionKb();
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        int screens = 0;
        java.util.List<String> unanswered = new java.util.ArrayList<>();
        for (String locale : KnowledgeBaseLoader.LOCALES) {
            for (KbArticle a : corpus.articles(locale)) {
                if (a.screens().isEmpty()) continue;
                screens++;
                assertThat(a.questions()).as(locale + "/" + a.id()).isNotEmpty();
                for (String q : a.questions()) {
                    if (kb.search(locale, q, null, 4).isEmpty()) unanswered.add(locale + "/" + a.id() + " : " + q);
                }
                for (String screen : a.screens()) {
                    assertThat(kb.screen(locale, screen)).as(screen).contains(a);
                }
            }
        }
        assertThat(unanswered).isEmpty();
        assertThat(screens).isGreaterThanOrEqualTo(80);
    }

    @Test
    void laVideoDAccueilTrouveSaFicheSansPrendreCelleDesTutoriels() {
        KnowledgeBase kb = productionKb();
        assertThat(firstHit(kb, "fr", "Pourquoi une vidéo de présentation s'affiche à l'ouverture ?")).isEqualTo("video-accueil");
        assertThat(firstHit(kb, "fr", "Comment revoir la vidéo d'accueil ?")).isEqualTo("video-accueil");
        assertThat(firstHit(kb, "en", "Why does a welcome video pop up?")).isEqualTo("video-accueil");
        assertThat(firstHit(kb, "fr", "Où sont les tutoriels ?")).isEqualTo("tutoriels-videos");
        assertThat(firstHit(kb, "en", "Where are the tutorials?")).isEqualTo("tutoriels-videos");
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream().filter(a -> a.id().equals("video-accueil"))
                    .findFirst().orElseThrow();
            // Route existante de l'app (router.dart), déjà autorisée par la fiche des tutoriels.
            assertThat(fiche.routes()).extracting(KbRoute::path).containsExactly("/profile/community");
        }
    }

    @Test
    void leColisNonConformeMeneAuRefusDuVoyageur() {
        KnowledgeBase kb = productionKb();
        assertThat(firstHit(kb, "fr", "Le colis ne correspond pas à ce qui a été déclaré, que faire ?"))
                .isEqualTo("colis-non-conforme");
        assertThat(firstHit(kb, "fr", "Comment corriger le prix d'un colis mal déclaré ?"))
                .isEqualTo("colis-non-conforme");
        assertThat(firstHit(kb, "en", "The parcel doesn't match what was declared, what can I do?"))
                .isEqualTo("colis-non-conforme");
    }

    @Test
    void leSupplementDePrixTrouveSaFicheDansLesDeuxLangues() {
        KnowledgeBase kb = productionKb();
        assertThat(firstHit(kb, "fr", "Comment demander un supplément à l'expéditeur ?")).isEqualTo("supplement-prix");
        assertThat(firstHit(kb, "fr", "Le voyageur me demande de payer plus, que faire ?")).isEqualTo("supplement-prix");
        assertThat(firstHit(kb, "fr", "supplément")).isEqualTo("supplement-prix");
        assertThat(firstHit(kb, "en", "How do I request an extra charge?")).isEqualTo("supplement-prix");
        assertThat(firstHit(kb, "en", "The traveler asks me to pay more, what can I do?")).isEqualTo("supplement-prix");
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream().filter(a -> a.id().equals("supplement-prix"))
                    .findFirst().orElseThrow();
            // Règles réelles du code (BidSupplementProperties) : bornes, plafond, délai, marge avant départ.
            assertThat(fiche.body()).as(locale).contains("300").contains("2").contains("15").contains("30");
            assertThat(fiche.routes()).extracting(KbRoute::path).containsExactly("/demandes", "/envois", "/tracking");
        }
    }

    @Test
    void modifierUnColisAccepteTrouveSaFicheDansLesDeuxLangues() {
        KnowledgeBase kb = productionKb();
        assertThat(firstHit(kb, "fr", "Comment ajouter des kilos à mon colis déjà accepté ?")).isEqualTo("modifier-colis");
        assertThat(firstHit(kb, "fr", "Puis-je agrandir mon colis ?")).isEqualTo("modifier-colis");
        assertThat(firstHit(kb, "fr", "modifier mon colis")).isEqualTo("modifier-colis");
        assertThat(firstHit(kb, "en", "How do I add kilos to my accepted parcel?")).isEqualTo("modifier-colis");
        assertThat(firstHit(kb, "en", "Can I change my parcel after it was accepted?")).isEqualTo("modifier-colis");
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        Map<String, List<String>> phrases = Map.of(
                "fr", List.of("48 h", "2 modifications acceptées au plus", "2 h 15 avant le départ",
                        "le voyageur règle la commission Yadony de la modification",
                        "Solde du voyageur insuffisant : acceptation refusée, rien n'est débité, la demande reste ouverte",
                        "carte du voyageur refusée : rien n'est débité, retour en attente de réponse",
                        "Le voyageur peut réessayer jusqu'à l'échéance", "Commission rendue si le colis n'est pas livré", "Les kilos en plus ne sont pas là",
                        "Hors espèces, le colis et sa modification sont versés ensemble",
                        "remboursés ensemble", "demandez au voyageur d'ajuster le prix"),
                "en", List.of("48 hours", "at most 2 accepted changes", "2 h 15 before departure",
                        "the traveler pays the Yadony service fee of the change",
                        "Traveler's balance too low: acceptance refused, nothing is charged, the request stays open",
                        "traveler's card declined: nothing is charged, back to awaiting an answer",
                        "The traveler can retry until the deadline", "Fee returned if the parcel isn't delivered", "The extra kilos are not there",
                        "Outside cash, the parcel and its change are paid out together",
                        "refunded together", "ask the traveler to adjust the price"));
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream().filter(a -> a.id().equals("modifier-colis"))
                    .findFirst().orElseThrow();
            // Règles réelles du code (BidAmendmentProperties, BidAmendmentCashRail, BidAmendmentWindow).
            assertThat(fiche.body()).as(locale).contains(phrases.get(locale));
            // Route statique de l'app, déjà autorisée par d'autres fiches (pas de /bids nu).
            assertThat(fiche.routes()).extracting(KbRoute::path).containsExactly("/envois");
        }
    }

    @Test
    void lesFichesDePaiementEtDeRemiseParlentDeLaModificationDuColis() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        // Une phrase propre au complément ajouté dans chaque fiche (id -> [français, anglais]).
        Map<String, List<String>> complements = Map.of(
                "remboursement", List.of("les deux transactions sont rendues ensemble si le colis n'est pas livré",
                        "both transactions are returned together if the parcel isn't delivered"),
                "paiement-especes", List.of(
                        "Les frais de service de la modification sont prélevés au voyageur dès qu'il l'accepte",
                        "The change's service fee is taken from the traveler as soon as they accept it"),
                "quand-paye-voyageur", List.of("est versée en même temps que le colis, après la livraison",
                        "is paid out together with the parcel, after delivery"),
                "remise-colis", List.of("Les kilos en plus ne sont pas là", "The extra kilos are not there"));
        complements.forEach((id, phrases) -> {
            for (String locale : List.of("fr", "en")) {
                KbArticle fiche = corpus.articles(locale).stream().filter(a -> a.id().equals(id))
                        .findFirst().orElseThrow();
                assertThat(fiche.body()).as(locale + "/" + id).contains(phrases.get(locale.equals("fr") ? 0 : 1));
            }
        });
    }

    @Test
    void leNumeroDejaUtiliseMeneAChangerNumero() {
        // YADONY-FLUTTER-PROD-Y : le 409 « numéro déjà utilisé » doit trouver sa réponse.
        KnowledgeBase kb = productionKb();
        assertThat(firstHit(kb, "fr", "Ce numéro est déjà utilisé par un autre compte"))
                .isEqualTo("changer-numero");
        assertThat(firstHit(kb, "en", "This number is already used by another account"))
                .isEqualTo("changer-numero");
    }

    @Test
    void lesMotsSeulsUsuelsPassentLeSeuil() {
        KnowledgeBase kb = productionKb();
        assertThat(firstHit(kb, "fr", "remboursement")).isEqualTo("remboursement");
        assertThat(firstHit(kb, "fr", "litige")).isEqualTo("ouvrir-litige");
        assertThat(firstHit(kb, "fr", "numéro")).isEqualTo("changer-numero");
        assertThat(firstHit(kb, "fr", "paiement")).isEqualTo("securite-paiements");
        assertThat(firstHit(kb, "en", "dispute")).isEqualTo("ouvrir-litige");
    }

    @Test
    void lesQuestionsDeSocieteRamenentLaFicheSociete() {
        KnowledgeBase kb = productionKb();
        assertThat(firstHit(kb, "fr", "Comment ajouter un voyageur à ma société ?")).isEqualTo("societe-voyageurs");
        assertThat(firstHit(kb, "fr", "justificatif de société")).isEqualTo("societe-voyageurs");
        assertThat(firstHit(kb, "en", "How do I add a traveler to my business?")).isEqualTo("societe-voyageurs");
    }

    @Test
    void lesQuestionsDeVersementDUnParticulierNeRamenentPasLaFicheSociete() {
        KnowledgeBase kb = productionKb();
        for (String question : List.of("Pourquoi mon versement est retenu ?", "Quand suis-je payé ?")) {
            assertThat(kb.search("fr", question, null, 4)).as(question)
                    .noneMatch(h -> h.article().id().equals("societe-voyageurs"));
        }
        assertThat(firstHit(kb, "fr", "Quand suis-je payé ?")).isEqualTo("quand-paye-voyageur");
    }

    @Test
    void lesQuestionsHorsSujetNeRamenentAucuneFiche() {
        KnowledgeBase kb = productionKb();
        for (String question : List.of(
                "Quelle est la météo à Dakar demain ?",
                "Recette du thiéboudienne",
                "Qui a gagné la CAN ?",
                "Comment réparer ma voiture ?",
                "Qui est le président de la France ?",
                "Raconte-moi une blague")) {
            assertThat(kb.search("fr", question, null, 4)).as(question).isEmpty();
        }
        for (String question : List.of(
                "What is the weather in Dakar tomorrow?",
                "Who won the world cup?",
                "What is the capital of Australia?",
                "Who is the president of France?")) {
            assertThat(kb.search("en", question, null, 4)).as(question).isEmpty();
        }
    }

    @Test
    void uneRelanceEnChaineNeTrouveRienAvecLaSeuleQuestionPrecedente() {
        // FLUTTER-QV : « comment je fais ? » après « et après ? » ne passe pas le seuil, même avec la question
        // précédente à demi-poids ; la question d'avant (« Comment recharger mon solde ? ») ramène la fiche.
        // AssistantService relance alors avec les deux dernières questions utilisateur.
        KnowledgeBase kb = productionKb();
        assertThat(kb.search("fr", "comment je fais ?", "et après ?", 4)).isEmpty();
        assertThat(kb.search("fr", "comment je fais ?\net après ?\nComment recharger mon solde ?", null, 4))
                .first().extracting(h -> h.article().id()).isEqualTo("recharger-solde");
    }

    @Test
    void laDeuxiemeFicheDeLaDouaneNeVoleJamaisLaPremierePlace() {
        // « déclarer » est aussi dans « Valeur déclarée » : la fiche douane doit rester devant.
        List<String> ids = productionKb().search("fr", "Faut-il déclarer le colis à la douane ?", null, 4)
                .stream().map(h -> h.article().id()).toList();
        assertThat(ids).startsWith("douane");
    }

    @Test
    void livraisonConfirmeeCiteLeTitreReelDeLaFicheDestinataireAbsent() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        for (String locale : List.of("fr", "en")) {
            String title = corpus.articles(locale).stream().filter(a -> a.id().equals("destinataire-absent"))
                    .findFirst().orElseThrow().title();
            KbArticle livraison = corpus.articles(locale).stream().filter(a -> a.id().equals("livraison-confirmee"))
                    .findFirst().orElseThrow();
            assertThat(livraison.body()).as(locale).contains(title);
        }
    }

    @Test
    void moyensDePaiementNAnnoncentPasUnNombreQuIlsContredisent() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        for (String locale : List.of("fr", "en")) {
            KbArticle moyens = corpus.articles(locale).stream().filter(a -> a.id().equals("moyens-paiement"))
                    .findFirst().orElseThrow();
            assertThat(moyens.body()).as(locale).doesNotContainIgnoringCase("trois moyens")
                    .doesNotContainIgnoringCase("three methods");
        }
    }

    @Test
    void kycDelaiNeSeCaleSurLeMotMinutes() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        for (String locale : List.of("fr", "en")) {
            KbArticle delai = corpus.articles(locale).stream().filter(a -> a.id().equals("kyc-delai"))
                    .findFirst().orElseThrow();
            assertThat(delai.keywords()).as(locale).doesNotContain("minutes");
        }
    }

    private static Map<String, List<String>> cheminsParId(List<KbArticle> articles) {
        return articles.stream().collect(Collectors.toMap(KbArticle::id,
                a -> a.routes().stream().map(KbRoute::path).toList(), (x, y) -> x));
    }

    @Test
    void lesFichesDecouverteSontDesFonctionnalitesReellesDesDeuxLangues() {
        KnowledgeBase kb = productionKb();
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        java.util.Set<String> enIds = corpus.articles("en").stream().map(KbArticle::id)
                .collect(Collectors.toSet());
        java.util.Set<String> frIds = corpus.articles("fr").stream().map(KbArticle::id)
                .collect(Collectors.toSet());
        // Chaque exclusion désigne une fiche qui existe : une faute de frappe la laisserait passer.
        assertThat(frIds).containsAll(KnowledgeBase.NOT_DISCOVERABLE);
        assertThat(enIds).containsAll(KnowledgeBase.NOT_DISCOVERABLE);

        List<KbArticle> picked = kb.discoveryCandidates("fr", java.util.Set.of("parrainage"), "Comment recharger ?", 5);
        assertThat(picked).hasSize(5).allSatisfy(a -> {
            assertThat(a.screens()).isEmpty();
            assertThat(KnowledgeBase.NOT_DISCOVERABLE).doesNotContain(a.id());
            assertThat(a.id()).isNotEqualTo("parrainage");
            assertThat(enIds).contains(a.id());
        });
        assertThat(picked).doesNotHaveDuplicates();
        // Même question, même liste ; autre question, autre point de départ.
        assertThat(kb.discoveryCandidates("fr", java.util.Set.of("parrainage"), "Comment recharger ?", 5))
                .isEqualTo(picked);
        assertThat(kb.discoveryCandidates("en", java.util.Set.of(), "How do I top up?", 5))
                .allSatisfy(a -> assertThat(a.locale()).isEqualTo("en"));
        assertThat(kb.discoveryCandidates("fr", java.util.Set.of(), "q", 0)).isEmpty();
        assertThat(kb.discoveryCandidates("de", java.util.Set.of(), null, 1))
                .allSatisfy(a -> assertThat(a.locale()).isEqualTo("fr"));
    }

    private static java.util.Optional<KbArticle> article(String locale, String id) {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        return corpus.articles(locale).stream().filter(a -> a.id().equals(id)).findFirst();
    }

    private static String body(String locale, String id) {
        return article(locale, id).orElseThrow(() -> new AssertionError(locale + "/" + id)).body();
    }

    private static List<String> allBodies() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        return List.of("fr", "en").stream()
                .flatMap(locale -> corpus.articles(locale).stream())
                .map(KbArticle::body)
                .toList();
    }

    @Test
    void reporterTrajet_listsModeAwareReasons() {
        assertThat(body("fr", "reporter-trajet")).contains("Panne ou contretemps").contains("Vol annulé")
                .contains("Transport annulé").contains("Voyage repoussé").contains("Autre raison");
        assertThat(body("en", "reporter-trajet")).contains("Breakdown or setback").contains("Flight canceled")
                .contains("Transport canceled").contains("Trip postponed").contains("Other reason");
        assertThat(article("fr", "reporter-trajet").orElseThrow().keywords()).contains("panne", "transport annulé");
    }

    @Test
    void annulerTrajet_firstReasonFollowsTheMode() {
        assertThat(body("fr", "annuler-trajet")).contains("vol annulé").contains("panne ou contretemps")
                .contains("transport annulé");
        assertThat(body("en", "annuler-trajet")).contains("flight canceled").contains("breakdown or setback")
                .contains("transport canceled");
    }

    @Test
    void ecranCreerTrajet_describesBothVersions() {
        assertThat(body("fr", "ecran-creer-trajet")).contains("9 écrans").contains("3 étapes")
                .contains("« Lieux et capacité »").contains("Publier mon trajet").contains("Passer");
        assertThat(body("en", "ecran-creer-trajet")).contains("9 screens").contains("3 steps")
                .contains("\"Places and capacity\"").contains("Post my trip").contains("Skip");
    }

    @Test
    void publierTrajetEtapes_describesTheSixScreens() {
        assertThat(body("fr", "publier-trajet-etapes")).contains("toujours l'avion").contains("20 h")
                .contains("Qui fait ce voyage ?").contains("Vos prix par article").contains("Enregistrer en brouillon");
        assertThat(body("en", "publier-trajet-etapes")).contains("always plane").contains("8 pm")
                .contains("Who is making this trip?").contains("Your prices per item").contains("Save as draft");
    }

    @Test
    void proposerTrajet_describesTheModeStep() {
        assertThat(body("fr", "proposer-trajet")).contains("9 écrans").contains("3 étapes")
                .contains("mode si plusieurs sont proposés").contains("« Lieux et capacité »");
        assertThat(body("en", "proposer-trajet")).contains("9 screens").contains("3-step")
                .contains("mode if several are offered").contains("\"Places and capacity\"");
    }

    @Test
    void modesTransport_existsInBothLanguages() {
        assertThat(article("fr", "modes-transport")).isPresent();
        assertThat(article("en", "modes-transport")).isPresent();
        assertThat(body("fr", "modes-transport")).contains("3 jours").contains("14 jours").contains("120 jours");
        assertThat(body("en", "modes-transport")).contains("3 days").contains("14 days").contains("120 days");
        assertThat(article("fr", "modes-transport").orElseThrow().keywords())
                .contains("bateau", "route", "voiture", "car", "camion", "conteneur", "mode de transport");
    }

    @Test
    void envoyerColis_noLongerSaysLuggage() {
        assertThat(body("fr", "envoyer-colis")).doesNotContain("bagages");
        assertThat(body("en", "envoyer-colis")).doesNotContain("luggage");
    }

    @Test
    void ecranNouvelleDemande_describesTheTransportModeAndTheAiIcon() {
        assertThat(body("fr", "ecran-nouvelle-demande")).contains("Mode de transport").contains("Peu importe")
                .contains("Créer avec l'IA");
        assertThat(body("en", "ecran-nouvelle-demande")).contains("Transport mode").contains("Any")
                .contains("Create with AI");
    }

    @Test
    void valeurColis_fichesMentionThe500EuroThresholdAndTheSeizureRisk() {
        assertThat(body("fr", "valeur-declaree")).contains("Valeur estimée du colis").contains("500 €")
                .contains("saisie douanière").doesNotContain("ne demande aucune valeur");
        assertThat(body("en", "valeur-declaree")).contains("Estimated parcel value").contains("€500")
                .contains("customs seizure").doesNotContain("does not ask for a declared value");
        for (String id : new String[] {"douane", "ecran-nouvelle-offre", "objets-interdits"}) {
            assertThat(body("fr", id)).as("fr " + id).contains("500 €").contains("saisie douanière");
            assertThat(body("en", id)).as("en " + id).contains("€500").contains("customs seizure");
        }
        assertThat(body("fr", "objets-interdits")).contains("armes, drogues, liquides inflammables et espèces");
        assertThat(body("en", "objets-interdits")).contains("weapons, drugs, flammable liquids and cash");
        assertThat(body("fr", "ecran-nouvelle-demande")).contains("Valeur estimée du colis").contains("500 €");
        assertThat(body("en", "ecran-nouvelle-demande")).contains("Estimated parcel value").contains("€500");
        // La case douane est à cocher quelle que soit la valeur (10/12/2026).
        for (String id : new String[] {"valeur-declaree", "douane", "ecran-nouvelle-offre", "ecran-nouvelle-demande"}) {
            assertThat(body("fr", id)).as("fr " + id).containsIgnoringCase("quelle que soit la valeur");
            assertThat(body("en", id)).as("en " + id).containsIgnoringCase("whatever the");
        }
    }

    @Test
    void ecranNouvelleOffre_describesTheFourStepFlow() {
        assertThat(body("fr", "ecran-nouvelle-offre")).contains("4 écrans").contains("Le destinataire a un compte Yadony")
                .contains("« Autre »").contains("« Suivant »").contains("en orange").contains("« Payer »")
                .contains("« Envoyer ma demande »").contains("« Envoyer ma proposition »")
                .doesNotContain("VOTRE PROPOSITION").doesNotContain("Choisir mes articles").doesNotContain("minimum")
                .doesNotContain("—");
        assertThat(body("en", "ecran-nouvelle-offre")).contains("4 screens")
                .contains("The recipient has a Yadony account").contains("\"Other\"").contains("\"Next\"")
                .contains("in orange").contains("\"Pay\"").contains("\"Send my request\"")
                .contains("\"Send my proposal\"").doesNotContain("YOUR PROPOSAL").doesNotContain("Choose my items")
                .doesNotContain("minimum").doesNotContain("—");
    }

    @Test
    void rechercherTrajet_describesTheTransportChipAndSection() {
        assertThat(body("fr", "rechercher-trajet")).contains("« Transport »");
        assertThat(body("en", "rechercher-trajet")).contains("\"Transport\"");
        assertThat(body("fr", "ecran-composer-recherche")).contains("TRANSPORT").contains("Tous");
        assertThat(body("en", "ecran-composer-recherche")).contains("TRANSPORT").contains("All");
    }

    @Test
    void lesFichesModesDeTransport_gardentLesLimites_etSansTiretCadratin() {
        List<String> ids = List.of("reporter-trajet", "annuler-trajet", "proposer-trajet", "ecran-creer-trajet",
                "envoyer-colis", "ecran-nouvelle-demande", "rechercher-trajet", "ecran-composer-recherche",
                "modes-transport", "kilos-prix", "preparer-colis", "trajets-recurrents", "modeles-trajet");
        for (String locale : List.of("fr", "en")) {
            for (String id : ids) {
                KbArticle fiche = article(locale, id).orElseThrow();
                assertThat(fiche.body().length()).as(locale + "/" + id)
                        .isLessThanOrEqualTo(fiche.screens().isEmpty() ? 2000 : 600);
                assertThat(fiche.body()).as(locale + "/" + id).doesNotContain("\u2014");
            }
        }
    }

    @Test
    void ecranCreerTrajet_describesRoadSize() {
        assertThat(body("fr", "proposer-trajet")).contains("Taille max d'un colis").contains("Autre date");
        assertThat(body("fr", "ecran-creer-trajet")).doesNotContain("Mes modèles");
        assertThat(body("en", "proposer-trajet")).contains("Max parcel size");
    }

    @Test
    void proposerTrajet_describesRoadCapacityAndAirCap() {
        assertThat(body("fr", "proposer-trajet")).contains("14 jours").contains("tonnes")
                .contains("Poids max par colis").contains("999 kg");
        assertThat(body("en", "proposer-trajet")).contains("14 days").contains("tons")
                .contains("Max weight per parcel").contains("999 kg");
    }

    @Test
    void envoyerColis_roadHasNo32kgCap() {
        assertThat(body("fr", "envoyer-colis")).contains("999 999 kg").contains("32 kg").contains("560 €")
                .contains("1 000 000");
        assertThat(body("en", "envoyer-colis")).contains("999,999 kg").contains("32 kg").contains("560 €")
                .contains("1,000,000");
        assertThat(body("fr", "preparer-colis")).contains("999 999 kg").contains("32 kg");
        assertThat(body("en", "preparer-colis")).contains("999,999 kg").contains("32 kg");
    }

    @Test
    void kilosPrix_describesMaxParcelWeightAndSize() {
        assertThat(body("fr", "kilos-prix")).contains("Poids max par colis").contains("Taille max d'un colis");
        assertThat(body("en", "kilos-prix")).contains("Max weight per parcel").contains("Max parcel size");
    }

    @Test
    void composerRecherche_mentionsPassePar() {
        assertThat(body("fr", "ecran-composer-recherche")).contains("PASSE PAR").contains("TAILLE DU COLIS");
        assertThat(body("en", "ecran-composer-recherche")).contains("PASSES THROUGH").contains("PARCEL SIZE");
        assertThat(body("fr", "rechercher-trajet")).contains("« Taille »").contains("Passe par");
        assertThat(body("en", "rechercher-trajet")).contains("\"Size\"").contains("Passes through");
    }

    @Test
    void modesTransport_roadIsTonsAndSize() {
        assertThat(body("fr", "modes-transport")).contains("tonnes").contains("14 jours").doesNotContain("Récupération chez moi");
        assertThat(body("en", "modes-transport")).contains("tons").contains("14 days");
    }

    @Test
    void modelesEtSeries_gardentModeCapaciteTailleEtPoidsMax() {
        assertThat(body("fr", "modeles-trajet")).contains("Partir d'un modèle ?").contains("14 jours")
                .contains("poids max");
        assertThat(body("en", "modeles-trajet")).contains("Start from a template?").contains("14 days")
                .contains("max weight");
        assertThat(body("fr", "trajets-recurrents")).contains("40 kg");
        assertThat(body("en", "trajets-recurrents")).contains("40 kg");
    }

    @Test
    void fichesBateau_decriventLeM3LaFourchetteLesRetardsEtLaGarde() {
        List<String> ids = List.of("modes-transport", "proposer-trajet", "envoyer-colis", "reporter-trajet",
                "preparer-colis", "rechercher-trajet");
        for (String id : ids) {
            for (String locale : List.of("fr", "en")) {
                assertThat(article(locale, id)).as(locale + "/" + id).isPresent();
            }
        }
        assertThat(body("fr", "modes-transport")).contains("m³").contains("GP Pro").contains("fourchette")
                .contains("retard").doesNotContain("Paris-Dakar");
        assertThat(body("en", "modes-transport")).contains("m³").contains("GP Pro").contains("range")
                .contains("delay").doesNotContain("Paris-Dakar");
        assertThat(body("fr", "proposer-trajet")).contains("GP Pro et aux comptes PRO").contains("prix au m³");
        assertThat(body("en", "proposer-trajet")).contains("GP Pro and PRO accounts").contains("price per m³");
        assertThat(body("fr", "envoyer-colis")).contains("dimensions").contains("400").contains("m³");
        assertThat(body("en", "envoyer-colis")).contains("dimensions").contains("400").contains("m³");
        assertThat(body("fr", "reporter-trajet")).contains("retard").contains("300 caractères").contains("port encombré");
        assertThat(body("en", "reporter-trajet")).contains("delay").contains("300 characters").contains("port congestion");
        assertThat(body("fr", "rechercher-trajet")).contains("volume minimal").contains("prix maximal au m³");
        assertThat(body("en", "rechercher-trajet")).contains("minimum volume").contains("maximum price per m³");
        assertThat(body("fr", "preparer-colis")).contains("longueur, largeur, hauteur");
        assertThat(body("en", "preparer-colis")).contains("length, width, height");
    }

    @Test
    void fichesBateau_ditentQuandIlEstPropose_etNeDisentPasQueLeVolumeSertAuPrixAvantBB2() {
        // Fiches lues depuis le jar : une phrase sans condition décrirait un mode fermé après un déploiement.
        assertThat(body("fr", "proposer-trajet")).contains("Quand il est proposé, le bateau");
        assertThat(body("en", "proposer-trajet")).contains("When boat is offered, it is reserved");
        assertThat(body("fr", "envoyer-colis")).contains("Quand le bateau est proposé");
        assertThat(body("en", "envoyer-colis")).contains("When boat is offered");
        assertThat(body("fr", "preparer-colis")).contains("Quand le bateau est proposé");
        assertThat(body("en", "preparer-colis")).contains("When boat is offered");
        for (String locale : List.of("fr", "en")) {
            assertThat(body(locale, "envoyer-colis")).as(locale).doesNotContain("sert au prix")
                    .doesNotContain("sets the price");
            assertThat(body(locale, "preparer-colis")).as(locale).doesNotContain("sert au prix")
                    .doesNotContain("sets the price");
        }
    }

    @Test
    void fichesBateau_disentQueModelesEtRecurrencesSontRefuses_etQueLeM3SeFixeAvecLeVolume() {
        assertThat(body("fr", "modeles-trajet")).contains("bateau").contains("refusé");
        assertThat(body("en", "modeles-trajet")).contains("boat").contains("refused");
        assertThat(body("fr", "trajets-recurrents")).contains("bateau").contains("refusée");
        assertThat(body("en", "trajets-recurrents")).contains("boat").contains("refused");
        assertThat(body("fr", "kilos-prix")).contains("m³").contains("prix au m³").contains("« Kg libre » n'existe pas");
        assertThat(body("en", "kilos-prix")).contains("m³").contains("price per m³").contains("\"Free kilos\" does not exist");
    }

    @Test
    void ficheBateauPayeAuDepot_ditLaRealiteDuCode() {
        // PR B du lot 3 : transporteur vérifié payé au dépôt, QR de l'expéditeur et photo, aucun remboursement
        // automatique ensuite (409 deposit-paid-no-refund → support), pas de supplément après dépôt, avenant au m³.
        assertThat(body("fr", "paiement-depot-bateau")).contains("payé au dépôt").contains("GP Pro")
                .contains("QR du colis").contains("photo").contains("rien n'est remboursé automatiquement")
                .contains("support").contains("litige").contains("aucun supplément").contains("espèces")
                .contains("dimensions").contains("sans indiquer de kilos").contains("ajouter du volume")
                .contains("prix au m³");
        assertThat(body("en", "paiement-depot-bateau")).contains("paid when the parcel is dropped off")
                .contains("GP Pro").contains("QR code").contains("photo")
                .contains("nothing is refunded automatically").contains("support").contains("dispute")
                .contains("no extra charge").contains("cash").contains("dimensions").contains("without giving kilos")
                .contains("add volume").contains("price per m³");
        assertThat(body("fr", "modes-transport")).contains("à son dépôt");
        assertThat(body("en", "modes-transport")).contains("dropped off");
        for (String id : List.of("annuler-envoi", "annuler-trajet", "colis-non-conforme")) {
            assertThat(body("fr", id)).as("fr/" + id).contains("support");
            assertThat(body("en", id)).as("en/" + id).contains("support");
        }
        KnowledgeBase kb = productionKb();
        assertThat(firstHit(kb, "fr", "Mon colis bateau est payé au dépôt, puis-je être remboursé ?"))
                .isEqualTo("paiement-depot-bateau");
        assertThat(firstHit(kb, "en", "My boat parcel was paid at drop-off, can I get a refund?"))
                .isEqualTo("paiement-depot-bateau");
    }

    @Test
    void achatEnLigne_existeEnFrEtEn_memeIdEtRoute_sansTauxNiMontant_etLesFichesVoisinesLaMentionnent() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        Map<String, List<String>> faits = Map.of(
                "fr", List.of("« Ajouter »", "avant de répondre",
                        "N'achetez rien tant qu'il n'a pas accepté",
                        "par carte ou Mobile Money, ou en espèces à la livraison si l'app vous le propose",
                        "Dès qu'il a accepté", "son adresse s'affiche", "2 jours avant le départ", "reporté",
                        "sans frais", "60 jours", "jamais « absent »"),
                "en", List.of("\"Add\"", "before answering",
                        "Do not buy anything until they have accepted",
                        "by card or Mobile Money, or cash on delivery when the app offers it",
                        "As soon as they have accepted", "their address appears", "2 days before departure",
                        "postponed", "free of charge", "60 days", "never be reported"));
        Map<String, String> labels = Map.of("fr", "Mes colis", "en", "My parcels");
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("achat-en-ligne")).findFirst().orElseThrow();
            assertThat(fiche.routes()).as(locale).extracting(KbRoute::path).containsExactly("/envois", "/shopping");
            assertThat(fiche.routes().get(0).label()).as(locale).isEqualTo(labels.get(locale));
            assertThat(fiche.body()).as(locale).contains(faits.get(locale))
                    .doesNotContain("%", "€", "EUR", "carte bancaire seulement", "bank card only");
            assertThat(fiche.body().length()).as(locale).isLessThanOrEqualTo(2000);
        }
        // Les fiches dont une phrase devenait fausse pour ce colis renvoient vers la nouvelle.
        for (String id : List.of("remise-colis", "annuler-envoi")) {
            assertThat(body("fr", id)).as("fr/" + id).contains("« achat en ligne »").contains("fiche « Colis achat en ligne »");
            assertThat(body("en", id)).as("en/" + id).contains("\"Online purchase\"").contains("\"Online-purchase parcel\"");
        }
    }

    /**
     * Vitrine Shopping (lots 2 et 2b) : la fiche renvoie vers l'écran « Shopping » (bouton « Y aller » : la route fait
     * partie de la liste blanche) et explique le parcours : boutique, articles ajoutés à la sélection, voyageur trouvé,
     * son accord attendu, PUIS la commande chez le marchand livrée à son adresse (le panier ne se remplit plus avant).
     */
    @Test
    void achatEnLigne_renvoieVersLaVitrineShopping_enFrEtEn_sousLaLimite() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        Map<String, List<String>> parcours = Map.of(
                "fr", List.of("partie Shopping de l'accueil", "choisissez une boutique",
                        "« Ajouter », puis « Réserver »",
                        "N'achetez rien tant qu'il n'a pas accepté",
                        "Commandez alors chez le marchand en faisant livrer à cette adresse"),
                "en", List.of("Shopping section of the home screen", "choose a shop",
                        "\"Add\", then \"Book\"",
                        "Do not buy anything until they have accepted",
                        "Then order from the merchant, with delivery to that address"));
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("achat-en-ligne")).findFirst().orElseThrow();
            assertThat(fiche.routes()).as(locale).anySatisfy(route -> {
                assertThat(route.path()).isEqualTo("/shopping");
                assertThat(route.label()).isEqualTo("Shopping");
            });
            assertThat(fiche.body()).as(locale).contains(parcours.get(locale))
                    .doesNotContain("remplissez votre panier", "fill your cart");
            assertThat(fiche.body().length()).as(locale).isLessThan(2000);
        }
        assertThat(productionKb().routeWhitelist()).contains("/shopping", "/envois");
    }

    /**
     * Shopping lot 2b : la sélection d'articles remplace « le lien du panier ou une capture » (un lien de panier mène à
     * l'accueil du marchand), la capture reste possible. Lot 4 : le transport d'un achat en ligne se paie par carte,
     * Mobile Money ou en espèces à la livraison, selon le trajet. Routes inchangées.
     */
    @Test
    void achatEnLigne_laSelectionRemplaceLeLienDuPanier_etLeTransportSePaieAussiEnEspecesALaLivraison() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        Map<String, List<String>> selection = Map.of(
                "fr", List.of("Sur la page de chaque article, touchez « Ajouter »",
                        "Le voyageur voit la photo, le nom, le prix et le lien de chaque article avant de répondre",
                        "Vous pouvez aussi joindre une capture de votre panier.",
                        "Le transport se paie après l'accord sur le prix, par carte ou Mobile Money, ou en espèces à "
                                + "la livraison si l'app vous le propose."),
                "en", List.of("On each item's page, tap \"Add\"",
                        "The traveler sees the photo, name, price and link of each item before answering",
                        "You can also attach a screenshot of your cart.",
                        "Transport is paid after the price is agreed, by card or Mobile Money, or cash on delivery "
                                + "when the app offers it."));
        Map<String, List<String>> keywords = Map.of("fr", List.of("sélection", "article"),
                "en", List.of("selection", "item"));
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("achat-en-ligne")).findFirst().orElseThrow();
            assertThat(fiche.body()).as(locale).contains(selection.get(locale))
                    .doesNotContain("le lien du panier ou une capture", "the cart link or a screenshot")
                    // Lot 2c : l'ajout réussit toujours (titre de la page à défaut), la capture n'est plus un repli.
                    .doesNotContain("Si vous ne pouvez pas ajouter vos articles", "If you cannot add your items");
            assertThat(fiche.keywords()).as(locale).containsAll(keywords.get(locale));
            assertThat(fiche.routes()).as(locale).extracting(KbRoute::path).containsExactly("/envois", "/shopping");
            assertThat(fiche.body().length()).as(locale).isLessThan(2000);
        }
    }

    /**
     * Shopping en 3 étapes, lot 5 : commander et suivre a sa propre fiche. Elle dit la réalité : l'app ne remplit pas le
     * panier, le numéro est facultatif, et un achat arrivé trop tard attend le prochain voyage ou s'annule sans frais.
     */
    @Test
    void commanderAchat_existeEnFrEtEn_etRepondAuxQuestionsDuLot5() {
        KnowledgeBase kb = productionKb();
        Map<String, List<String>> faits = Map.of(
                "fr", List.of("« Ouvrir »", "ne remplit pas le panier", "« C'est commandé »", "facultatifs",
                        "prochain voyage vers la même ville", "au même prix", "annuler sans frais", "60 jours",
                        "ce jour compris", "deux onglets", "« Discussion »", "Si le voyageur n'a pas partagé de numéro, donnez le vôtre"),
                "en", List.of("\"Open\"", "does not fill the cart", "\"I've ordered\"", "optional",
                        "next trip to the same city", "at the same price", "cancel free of charge", "60 days",
                        "that day included", "two tabs", "\"Discussion\"", "If the traveler has not shared a number, give yours"));
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("commander-achat")).findFirst().orElseThrow();
            assertThat(fiche.routes()).as(locale).extracting(KbRoute::path).containsExactly("/envois", "/shopping");
            assertThat(fiche.body()).as(locale).contains(faits.get(locale)).doesNotContain("—", "%", "€");
        }
        assertThat(firstHit(kb, "fr", "J'ai commandé mais je n'ai pas le numéro de commande")).isEqualTo("commander-achat");
        assertThat(firstHit(kb, "fr", "Mon achat est arrivé trop tard, le voyageur est parti")).isEqualTo("commander-achat");
        assertThat(firstHit(kb, "en", "I ordered but I don't have the order number")).isEqualTo("commander-achat");
    }

    /**
     * Shopping lot 2c : la sélection a sa propre fiche (la fiche achat-en-ligne approchait des 2 000 caractères), même
     * {@code id} en français et en anglais, bouton « Y aller » vers l'écran Shopping. Elle dit la réalité de l'app :
     * l'ajout réussit toujours (titre de la page à défaut), quantité de 1 à 99 et précisions de 120 caractères (bornes
     * du back), une ligne par précision, prix indicatif « ≈ » dans la devise du lecteur, changement de boutique sans
     * perte, une demande par boutique, rien à payer au marchand avant l'accord du voyageur.
     */
    @Test
    void selectionShopping_existeEnFrEtEn_memeIdEtRoute_avecLesBornesDuBack_sousLaLimite() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        Map<String, List<String>> faits = Map.of(
                "fr", List.of("« Ajouter »", "le lien de la page ouverte", "au titre de la page",
                        "la quantité (1 à 99)", "120 caractères au plus", "« Passer »",
                        "« Ajouté »", "« Ajouter une autre taille »", "une ligne à part", "« ≈ »",
                        "le marchand facture dans sa devise", "« Continuer vos achats »",
                        "sans perdre votre liste", "une seule boutique", "« Réserver »",
                        "après l'accord du voyageur",
                        // Shopping en 3 étapes, lot 1 : la liste survit à la fermeture de l'app.
                        "gardée 7 jours sur ce téléphone, même si l'app est fermée",
                        "« Attendez avant de payer »"),
                "en", List.of("\"Add\"", "the link of the open page", "under the page title",
                        "the quantity (1 to 99)", "120 characters at most", "\"Skip\"",
                        "\"Added\"", "\"Add another size\"", "a separate line", "\"≈\"",
                        "the merchant charges in their currency", "\"Keep shopping\"",
                        "without losing your list", "a single shop", "\"Book\"",
                        "once the traveler has accepted",
                        "kept for 7 days on this phone, even if the app is closed",
                        "\"Wait before you pay\""));
        Map<String, List<String>> keywords = Map.of(
                "fr", List.of("Ma liste", "sélection", "Ma sélection", "quantité", "taille", "couleur", "précisions",
                        "autre taille", "devise", "changer de boutique"),
                "en", List.of("My list", "selection", "My selection", "quantity", "size", "color", "details", "another size",
                        "currency", "change shop"));
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("selection-shopping")).findFirst().orElseThrow();
            assertThat(fiche.routes()).as(locale).singleElement().satisfies(route -> {
                assertThat(route.path()).isEqualTo("/shopping");
                assertThat(route.label()).isEqualTo("Shopping");
            });
            assertThat(fiche.screens()).as(locale).isEmpty();
            assertThat(fiche.keywords()).as(locale).containsAll(keywords.get(locale));
            assertThat(fiche.body()).as(locale).contains(faits.get(locale))
                    .doesNotContain("Ajouter à la main", "Add manually", "€", "EUR", "%")
                    .doesNotContain("elle disparaît", "it is gone", "Ma sélection", "My selection");
            assertThat(fiche.body().length()).as(locale).isBetween(200, 2000);
        }
        assertThat(productionKb().routeWhitelist()).contains("/shopping");
    }

    /** Shopping en 3 étapes, lot 2 : la ville, le voyageur, puis la boutique avec son dernier jour pour commander. */
    @Test
    void accueilShopping_expliqueLaVilleLeVoyageurEtLaDateLimite_enFrEtEn() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        Map<String, List<String>> faits = Map.of(
                "fr", List.of("« Livrer à … »", "« Qui vous l'apporte ? »", "moins 2 jours", "« Jusqu'au 27 déc. »",
                        "ce jour compte encore", "« trop tard pour … »", "25 jours",
                        "« Créer une alerte »", "« Préparer ma liste »", "« Vérifier »", "touchez la date voulue"),
                "en", List.of("\"Deliver to …\"", "\"Who brings it to you?\"", "minus 2 days", "\"By Dec 27\"",
                        "that day still counts", "\"too late for …\"", "25 days",
                        "\"Create an alert\"", "\"Prepare my list\"", "\"Verify\"", "tap the date you want"));
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("accueil-shopping")).findFirst().orElseThrow();
            assertThat(fiche.routes()).as(locale).extracting(KbRoute::path).containsExactly("/shopping");
            assertThat(fiche.body()).as(locale).contains(faits.get(locale)).doesNotContain("\u2014");
            assertThat(fiche.body().length()).as(locale).isLessThanOrEqualTo(2000);
        }
        KnowledgeBase kb = productionKb();
        assertThat(kb.search("fr", "Comment changer de ville de livraison dans Shopping ?", null, 4))
                .extracting(h -> h.article().id()).contains("accueil-shopping");
        assertThat(kb.search("en", "What is the last day to order from a shop?", null, 4))
                .extracting(h -> h.article().id()).contains("accueil-shopping");
    }

    /** Shopping en 3 étapes, lot 3 : le voyageur règle l'option une fois, accepte en un geste, vérifie en trois. */
    @Test
    void optionAchatsVoyageur_expliqueLeReglageLaDemandeEtLaReception_enFrEtEn() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        Map<String, List<String>> faits = Map.of(
                "fr", List.of("« Je reçois des achats en ligne »", "une seule fois", "poids maximum",
                        "« Tout est bon, je le garde »", "« Il y a un problème »", "trois gestes",
                        "le numéro à appeler pour la livraison", "Ce numéro est facultatif"),
                "en", List.of("\"I receive online purchases\"", "only once", "maximum weight",
                        "\"All good, I keep it\"", "\"There is a problem\"", "three steps",
                        "the number to call for the delivery", "This number is optional"));
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("option-achats-voyageur")).findFirst().orElseThrow();
            assertThat(fiche.routes()).as(locale).extracting(KbRoute::path).containsExactly("/announcements/trips");
            assertThat(fiche.body()).as(locale).contains(faits.get(locale)).doesNotContain("\u2014");
            assertThat(fiche.body().length()).as(locale).isLessThanOrEqualTo(2000);
        }
        KnowledgeBase kb = productionKb();
        assertThat(kb.search("fr", "Comment recevoir des achats en ligne chez moi en tant que voyageur ?", null, 4))
                .extracting(h -> h.article().id()).contains("option-achats-voyageur");
        assertThat(kb.search("fr", "Quel numéro le livreur va appeler chez moi ?", null, 4))
                .extracting(h -> h.article().id()).contains("option-achats-voyageur");
        assertThat(kb.search("en", "How do I receive online purchases at home as a traveler?", null, 4))
                .extracting(h -> h.article().id()).contains("option-achats-voyageur");
    }

    /** Colis d'une ville voisine : la fiche dit où le colis est livré, et répond aux deux rôles. */
    @Test
    void trajetVilleVoisine_ditOuLeColisEstLivre_enFrEtEn() {
        Map<String, List<String>> faits = Map.of(
                "fr", List.of("même pays", "« Un colis sur votre route »", "pas dans celles de la demande",
                        "avant d'accepter et avant de payer", "24 heures"),
                "en", List.of("same country", "\"A parcel on your way\"", "not those of the request",
                        "before you accept and before you pay", "24 hours"));
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = article(locale, "trajet-ville-voisine").orElseThrow();
            assertThat(fiche.body()).as(locale).contains(faits.get(locale)).doesNotContain("\u2014");
            assertThat(fiche.body().length()).as(locale).isLessThanOrEqualTo(2000);
        }
        KnowledgeBase kb = productionKb();
        assertThat(kb.search("fr", "Mon trajet arrive dans une ville différente du colis, puis-je le prendre ?", null, 4))
                .extracting(h -> h.article().id()).contains("trajet-ville-voisine");
        assertThat(kb.search("en", "Can I take a parcel to a different city in the same country?", null, 4))
                .extracting(h -> h.article().id()).contains("trajet-ville-voisine");
    }

    @Test
    void lesQuestionsSurLaSelectionShoppingTrouventSaFiche() {
        KnowledgeBase kb = productionKb();
        assertThat(kb.search("fr", "Comment indiquer la taille et la couleur d'un article de ma sélection ?", null, 4))
                .extracting(h -> h.article().id()).contains("selection-shopping");
        assertThat(kb.search("fr", "Où est ma liste d'articles Shopping ?", null, 4))
                .extracting(h -> h.article().id()).contains("selection-shopping");
        assertThat(kb.search("fr", "Comment ajouter une autre taille du même article ?", null, 4))
                .extracting(h -> h.article().id()).contains("selection-shopping");
        assertThat(kb.search("en", "How do I set the size and color of an item in my selection?", null, 4))
                .extracting(h -> h.article().id()).contains("selection-shopping");
    }

    @Test
    void laQuestionSurUnAchatLivreChezLeVoyageurTrouveLaFicheAchatEnLigne() {
        KnowledgeBase kb = productionKb();
        assertThat(kb.search("fr", "Comment faire livrer ma commande Shein chez un voyageur ?", null, 4))
                .extracting(h -> h.article().id()).contains("achat-en-ligne");
        assertThat(kb.search("en", "How do I have my Zara order delivered to a traveler?", null, 4))
                .extracting(h -> h.article().id()).contains("achat-en-ligne");
    }

    /**
     * Shopping lot 3 : trouver un voyageur (délais, livraison lente, une seule boutique) puis discuter de la commande
     * (vocaux, appels, contre-offres sans limite, 7 jours, paiement après l'accord ; lot 4 : espèces à la livraison
     * annoncées au voyageur avant son accord). Mêmes id et
     * routes en FR et EN, corps sous la limite, routes dans la liste blanche des boutons « Y aller ».
     */
    @Test
    void shoppingLot3_voyageursEtDiscussionDeCommande_existentEnFrEtEn_sousLaLimite() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        Map<String, List<String>> voyageurs = Map.of(
                "fr", List.of("au moins 2 jours après la date de livraison", "Temu 10 à 25", "AliExpress 15 à 35",
                        "ne peut pas être changée", "une seule boutique", "« Créer une alerte »"),
                "en", List.of("at least 2 days after the estimated delivery date", "Temu 10 to 25",
                        "AliExpress 15 to 35", "cannot be changed", "single shop", "\"Create an alert\""));
        Map<String, List<String>> discussion = Map.of(
                "fr", List.of("sans rien débiter", "Votre demande est une discussion", "aussi ouvert depuis Messages",
                        "Les messages vocaux et les appels s'ouvrent une fois le transport payé",
                        "reste caché jusque-là", "sans limite de tours",
                        "20 contre-offres par heure", "7 jours sans nouvelle proposition de prix",
                        "le voyageur le sait avant d'accepter"),
                "en", List.of("without charging anything", "Your request is a discussion", "also open from Messages",
                        "Voice messages and calls open once the transport is paid",
                        "stays hidden until then", "no limit on rounds",
                        "20 counter-offers per hour", "7 days without a new price offer",
                        "the traveler knows before accepting"));
        for (String locale : List.of("fr", "en")) {
            KbArticle v = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("voyageurs-commande")).findFirst().orElseThrow();
            assertThat(v.routes()).as(locale).extracting(KbRoute::path).containsExactly("/shopping");
            assertThat(v.routes().get(0).label()).as(locale).isEqualTo("Shopping");
            assertThat(v.body()).as(locale).contains(voyageurs.get(locale)).doesNotContain("« Autre site », 7 à 14", "\"Other site\", 7 to 14");
            assertThat(v.body().length()).as(locale).isLessThanOrEqualTo(2000);
            KbArticle d = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("discussion-commande")).findFirst().orElseThrow();
            assertThat(d.routes()).as(locale).extracting(KbRoute::path).containsExactly("/shopping", "/messages");
            assertThat(d.routes().get(1).label()).as(locale).isEqualTo("Messages");
            assertThat(d.body()).as(locale).contains(discussion.get(locale))
                    .doesNotContain("tant que le voyageur n'a pas accepté", "until the traveler has accepted");
            assertThat(d.body().length()).as(locale).isLessThanOrEqualTo(2000);
            KbArticle achat = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("achat-en-ligne")).findFirst().orElseThrow();
            assertThat(achat.body()).as(locale).contains(locale.equals("fr")
                    ? "« Réserver »" : "\"Book\"");
            assertThat(achat.body().length()).as(locale).isLessThan(2000);
        }
        assertThat(body("fr", "negocier-prix")).contains("sans limite de propositions").contains("7 jours");
        assertThat(body("en", "negocier-prix")).contains("no limit on offers").contains("7 days");
        assertThat(productionKb().routeWhitelist()).contains("/shopping", "/messages");
        KnowledgeBase kb = productionKb();
        assertThat(kb.search("fr", "Pourquoi Temu a une date de livraison fixe ?", null, 4))
                .extracting(h -> h.article().id()).contains("voyageurs-commande");
        assertThat(kb.search("en", "Can I call the traveler before they accept my order?", null, 4))
                .extracting(h -> h.article().id()).contains("discussion-commande");
    }

    /** Fiches que le lot 4 shopping (espèces à la livraison, fin du délai) fait évoluer, en français et en anglais. */
    private static final List<String> SHOPPING_LOT4_FICHES = List.of("voyageurs-commande", "discussion-commande",
            "achat-en-ligne", "selection-shopping", "paiement-especes", "moyens-paiement", "quand-paye-voyageur",
            "destinataire-absent", "recevoir-un-colis", "negocier-prix");

    /**
     * Shopping lot 4 : aucune fiche ne dit encore que les espèces sont impossibles pour un achat en ligne, ni ne propose
     * de choisir une date de livraison (la fin du délai de la boutique est toujours retenue). Corps sous la limite.
     */
    /**
     * Fenêtre de livraison (D12 de la recette du 17/12) : la boutique se reconnaît aussi au lien de chaque article, et
     * la plus lente fixe le délai. La fiche le dit en FR et en EN, sans perdre « une seule boutique ».
     */
    @Test
    void shoppingVoyageursCommande_delaiDeLaBoutiqueReconnueAuLienDesArticles() {
        assertThat(body("fr", "voyageurs-commande")).contains("d'après le lien de chaque article")
                .contains("la plus lente").contains("une seule boutique");
        assertThat(body("en", "voyageurs-commande")).contains("from each item's link")
                .contains("the slowest").contains("single shop");
    }

    @Test
    void shoppingFichesNeverDenyCashNorOfferADateChoice() {
        for (String id : SHOPPING_LOT4_FICHES) {
            assertThat(body("fr", id)).as("fr/" + id)
                    .doesNotContainIgnoringCase("espèces ne sont pas possibles")
                    .doesNotContainIgnoringCase("pas en espèces")
                    .doesNotContainIgnoringCase("choisir une date")
                    .doesNotContainIgnoringCase("choisissez une date")
                    .doesNotContainIgnoringCase("date plus proche")
                    .doesNotContain("sans message");
            assertThat(body("en", id)).as("en/" + id)
                    .doesNotContainIgnoringCase("cash is not possible")
                    .doesNotContainIgnoringCase("not in cash")
                    .doesNotContainIgnoringCase("pick a date")
                    .doesNotContainIgnoringCase("choose a date")
                    .doesNotContainIgnoringCase("earlier date")
                    .doesNotContain("without a message");
            for (String locale : List.of("fr", "en")) {
                assertThat(body(locale, id).length()).as(locale + "/" + id).isLessThanOrEqualTo(2000);
            }
        }
        assertThat(body("fr", "voyageurs-commande")).contains("toujours la fin du délai de la boutique")
                .contains("elle ne se choisit pas").contains("espèces à la livraison");
        assertThat(body("en", "voyageurs-commande")).contains("always the end of the shop's delivery range")
                .contains("it is not chosen").contains("cash on delivery");
        assertThat(body("fr", "negocier-prix")).contains("7 jours sans nouvelle proposition");
        assertThat(body("en", "negocier-prix")).contains("7 days without a new offer");
    }

    /**
     * Shopping « Réserver en quatre étapes » : la fiche dit ce que chaque écran demande, que le paiement ne propose que
     * les moyens du trajet, que rien ne se paie à l'envoi, la relance après 24 heures (jamais « n'a pas répondu » : il a
     * pu écrire), et l'adresse avant toute commande. Les autres fiches ne nomment plus l'ancien bouton « Proposer ma
     * commande ».
     */
    @Test
    void shoppingReserverEnQuatreEtapes_existeEnFrEtEn_etLAncienBoutonADisparu() {
        KbCorpus corpus = KnowledgeBaseLoader.load(new PathMatchingResourcePatternResolver(), "classpath:assistant/kb");
        Map<String, List<String>> faits = Map.of(
                "fr", List.of("poids estimé", "en quatre étapes", "parmi ceux que le voyageur accepte sur ce trajet",
                        "« Envoyer à … »", "vous ne payez rien à ce moment-là", "au bout de 24 heures",
                        "votre première demande reste ouverte", "comme une discussion avec le voyageur", "« Ligne par ligne »", "un mot pour le voyageur",
                        "donnez le vôtre à la boutique", "Ne commandez rien avant"),
                "en", List.of("estimated weight", "in four steps", "among the methods the traveler accepts on this trip",
                        "\"Send to …\"", "you pay nothing at that point", "after 24 hours",
                        "your first request stays open", "as a discussion with the traveler", "\"Line by line\"", "a word for the traveler",
                        "give yours to the shop", "Do not order before"));
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = corpus.articles(locale).stream()
                    .filter(a -> a.id().equals("reserver-commande")).findFirst().orElseThrow();
            assertThat(fiche.routes()).as(locale).extracting(KbRoute::path).containsExactly("/shopping", "/envois");
            assertThat(fiche.body()).as(locale).contains(faits.get(locale))
                    .doesNotContain("n'a pas répondu", "has not answered");
            assertThat(fiche.body().length()).as(locale).isBetween(200, 2000);
            for (String id : SHOPPING_LOT4_FICHES) {
                assertThat(body(locale, id)).as(locale + "/" + id)
                        .doesNotContain("« Proposer ma commande »", "\"Offer my order\"");
            }
        }
        KnowledgeBase kb = productionKb();
        assertThat(kb.search("fr", "Le voyageur n'accepte pas ma demande, puis-je en choisir un autre ?", null, 4))
                .extracting(h -> h.article().id()).contains("reserver-commande");
        assertThat(kb.search("en", "What happens after I book a traveler for my order?", null, 4))
                .extracting(h -> h.article().id()).contains("reserver-commande");
    }

    /**
     * Shopping lot 4 : les fiches d'argent disent l'exception de l'achat en ligne (payé à la livraison par la personne
     * qui reçoit le colis, qui vérifie, paie, puis donne son code ; colis gardé tant qu'il n'est pas payé), le
     * voyageur prévenu avant d'accepter et sa confirmation sans délai autre que le départ, les frais rendus si le colis n'est pas réclamé, et
     * le montant à préparer côté destinataire.
     */
    @Test
    void cashFichesMentionDelivery() {
        for (String id : List.of("paiement-especes", "moyens-paiement", "quand-paye-voyageur")) {
            assertThat(body("fr", id)).as("fr/" + id).containsIgnoringCase("achat en ligne").contains("à la livraison")
                    .contains("donne son code");
            assertThat(body("en", id)).as("en/" + id).containsIgnoringCase("online purchase").contains("on delivery");
        }
        assertThat(body("fr", "paiement-especes")).contains("le voyageur garde le colis tant qu'il n'est pas payé");
        assertThat(body("en", "paiement-especes")).contains("the traveler keeps the parcel until it is paid");
        assertThat(body("fr", "discussion-commande")).contains("le voyageur le sait avant d'accepter")
                .contains("sans autre délai que le départ du trajet").contains("Ne commandez rien avant")
                .contains("le voyageur garde le colis tant qu'il n'est pas payé");
        assertThat(body("en", "discussion-commande")).contains("the traveler knows before accepting")
                .contains("no deadline other than the trip's departure").contains("Do not order before")
                .contains("the traveler keeps the parcel until it is paid");
        assertThat(body("fr", "destinataire-absent")).contains("aucun paiement n'est libéré")
                .contains("frais de service avancés par le voyageur lui sont rendus");
        assertThat(body("en", "destinataire-absent")).contains("no payout is released")
                .contains("the service fee the traveler advanced is given back");
        assertThat(body("fr", "recevoir-un-colis")).contains("Si un montant en espèces est affiché")
                .contains("préparez-le");
        assertThat(body("en", "recevoir-un-colis")).contains("If a cash amount is shown").contains("have it ready");
        assertThat(body("fr", "selection-shopping")).contains("Elle s'efface à la déconnexion");
        assertThat(body("en", "selection-shopping")).contains("It is erased when you sign out");
        assertThat(body("fr", "achat-en-ligne")).contains("« Réserver » pour votre liste").contains("« Commander » pour un colis accepté");
        assertThat(body("en", "achat-en-ligne")).contains("\"Book\" for your list").contains("\"Order\" for an accepted parcel");
    }

    /**
     * Revue finale du lot 4 : les espèces ne sont annoncées que « si l'app vous le propose » (interrupteur fermé par
     * défaut, trajets espèces seules listés à la demande de l'app) ; pour une commande en ligne payée à la livraison, ni
     * supplément ni modification en espèces après l'accord ; la commission remboursée par la personne qui reçoit le
     * colis, à la livraison.
     */
    @Test
    void shoppingCashIsConditionalAndThePriceNeverChangesInCash() {
        for (String id : List.of("voyageurs-commande", "achat-en-ligne", "discussion-commande")) {
            assertThat(body("fr", id)).as("fr/" + id).contains("si l'app vous le propose");
            assertThat(body("en", id)).as("en/" + id).contains("when the app offers it");
        }
        assertThat(body("fr", "paiement-especes")).contains("Ni supplément ni modification en espèces après l'accord")
                .contains("annulez et refaites une proposition");
        assertThat(body("en", "paiement-especes")).contains("No extra charge or change in cash after the agreement")
                .contains("cancel and make a new offer");
        assertThat(body("fr", "discussion-commande")).contains("ni supplément ni modification en espèces");
        assertThat(body("en", "discussion-commande")).contains("no extra charge or change in cash");
        assertThat(body("fr", "supplement-prix"))
                .contains("Pas de supplément pour un achat en ligne payé en espèces à la livraison");
        assertThat(body("en", "supplement-prix"))
                .contains("No extra charge for an online purchase paid in cash on delivery");
        assertThat(body("fr", "negocier-prix")).contains("la personne qui reçoit le colis, à la livraison");
        assertThat(body("en", "negocier-prix")).contains("the person receiving the parcel, on delivery");
        for (String id : List.of("paiement-especes", "supplement-prix", "discussion-commande", "negocier-prix")) {
            for (String locale : List.of("fr", "en")) {
                assertThat(body(locale, id).length()).as(locale + "/" + id).isLessThan(2000);
            }
        }
    }

    @Test
    void fiches_noEmDash() {
        assertThat(allBodies()).isNotEmpty().noneMatch(b -> b.contains("\u2014"));
    }

    @Test
    void laQuestionSurLesModesDeTransportTrouveSaFiche() {
        KnowledgeBase kb = productionKb();
        assertThat(firstHit(kb, "fr", "Quels modes de transport existent sur Yadony ?")).isEqualTo("modes-transport");
        assertThat(firstHit(kb, "en", "Which transport modes exist on Yadony?")).isEqualTo("modes-transport");
    }

    @Test
    void ficheSerieDeTrajetsDansLaRecherche_existeEnFrEtEn() {
        assertThat(body("fr", "trajets-repetes-recherche")).contains("une seule carte").contains("« +N »")
                .contains("même parcours");
        assertThat(body("en", "trajets-repetes-recherche")).contains("single card").contains("\"+N\"");
    }

    /** Demandes sans annulation automatique : la fiche dit l'attente, la place prise à l'acceptation et la capacité. */
    @Test
    void demandeEnAttenteFicheDitPasDAnnulationAutomatiqueEtCapacite() {
        assertThat(body("fr", "demande-en-attente")).contains("ne s'annule jamais").contains("départ du trajet")
                .contains("augmenter la capacité").contains("ne prend aucune place");
        assertThat(body("en", "demande-en-attente")).contains("never cancelled").contains("trip departs")
                .contains("increase the trip's capacity").contains("takes no space");
    }

    /**
     * Roue des récompenses : gratuite, sans mise, pas ouverte partout, gains utiles dans Yadony seulement. Aucun chiffre :
     * tout se règle dans l'admin, les chances de gain sont dans les règles de l'app.
     */
    @Test
    void roueRecompenses_gratuiteEtSansChiffre() {
        KnowledgeBase kb = productionKb();
        for (String locale : List.of("fr", "en")) {
            KbArticle fiche = article(locale, "roue-recompenses").orElseThrow();
            assertThat(fiche.routes()).as(locale).extracting(KbRoute::path)
                    .containsExactly("/profile/wheel", "/profile/rewards");
            assertThat(fiche.title() + fiche.body()).as(locale).doesNotContainPattern("[0-9%€]");
        }
        assertThat(body("fr", "roue-recompenses")).contains("gratuite").contains("sans mise").contains("tous les pays")
                .contains("« Règles et chances de gain »").contains("seulement dans Yadony").contains("frais minimum");
        assertThat(body("en", "roue-recompenses")).contains("free").contains("no stake").contains("every country")
                .contains("\"Rules and odds\"").contains("only inside Yadony").contains("minimum fees");
        // Ce qui donne des chances, et ce qui les retire : jamais la seule création d'un trajet.
        assertThat(body("fr", "roue-recompenses")).contains("premier colis de votre trajet est confirmé")
                .contains("Créer un trajet ne suffit pas").contains("annulé ou remboursé").contains("est désactivé")
                .contains("garde sa remise").contains("litige ou de paiement contesté").contains("vous sont rendues")
                .contains("« Frais offerts »");
        assertThat(body("en", "roue-recompenses")).contains("first parcel of your trip is confirmed")
                .contains("Creating a trip is not enough").contains("cancelled or refunded").contains("is disabled")
                .contains("keeps its discount").contains("contested with the bank").contains("You get them back")
                .contains("\"No fees\"").doesNotContain("\"Free\"");
        assertThat(body("fr", "parrainage")).contains("Si la roue en or est ouverte");
        assertThat(body("en", "parrainage")).contains("If the golden wheel is open");
        assertThat(body("fr", "supprimer-compte")).contains("codes gagnés à la roue");
        assertThat(body("en", "supprimer-compte")).contains("codes won on the wheel");
        assertThat(firstHit(kb, "fr", "Comment tourner la roue des récompenses ?")).isEqualTo("roue-recompenses");
        assertThat(firstHit(kb, "en", "How do I spin the rewards wheel?")).isEqualTo("roue-recompenses");
        assertThat(firstHit(kb, "fr", "Où est le code gagné à la roue ?")).isEqualTo("roue-recompenses");
        assertThat(kb.routeWhitelist()).contains("/profile/wheel", "/profile/rewards");
    }
}
