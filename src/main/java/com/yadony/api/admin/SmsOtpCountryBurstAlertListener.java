package com.yadony.api.admin;

import com.yadony.api.smsotp.CodeChannel;
import com.yadony.api.smsotp.SmsOtpCountryBurstEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Alerte du back-office (Alertes, cloche, Sentry, Telegram) quand les codes SMS d'un pays sont
 * réservés aux inscrits après une rafale de nouveaux numéros (pompage du 28/12/2026). Une alerte
 * par pays et par jour : celle d'une attaque passée, restée ouverte, ne doit pas taire la suivante.
 *
 * <p>Écouteur SYNCHRONE dans la transaction d'envoi du code, annulée ensuite par le refus : l'alerte
 * s'écrit dans la transaction de {@link AdminAlertEscalator}, et rien ici ne doit lever.
 */
@Component
class SmsOtpCountryBurstAlertListener {

    static final String ALERT_PREFIX = "SMS_OTP_COUNTRY_";

    private static final Logger log = LoggerFactory.getLogger(SmsOtpCountryBurstAlertListener.class);

    private final AdminAlertEscalator alerts;

    SmsOtpCountryBurstAlertListener(AdminAlertEscalator alerts) {
        this.alerts = alerts;
    }

    @EventListener
    public void onCountryBurst(SmsOtpCountryBurstEvent event) {
        // WhatsApp passe outre « Pays sans SMS » : y ajouter l'indicatif n'arrêterait rien.
        boolean whatsApp = event.channel() == CodeChannel.WHATSAPP;
        String remedy = whatsApp ? "retirez l'indicatif de « Pays servis par WhatsApp » dans Paramètres"
                : "ajoutez l'indicatif à « Pays sans SMS » dans Paramètres";
        String detail = "Pompage de " + (whatsApp ? "codes WhatsApp" : "SMS") + " probable vers l'indicatif +" + event.callingCode() + " : "
                + event.unverifiedNumbers() + " nouveaux numéros en " + event.windowHours()
                + " h sans aucun code validé (plafond " + event.threshold() + "). Les numéros sans compte de "
                + "ce pays ne reçoivent plus de code et sont invités à passer par email, Google ou Apple ; les "
                + "inscrits et les autres pays ne sont pas touchés. L'envoi reprend tout seul quand la rafale "
                + "cesse. Si l'attaque dure, " + remedy + " ; si ce sont de vrais "
                + "inscrits, relevez-y le nombre de nouveaux numéros par pays et par heure.";
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("callingCode", event.callingCode());
        context.put("unverifiedNumbers", event.unverifiedNumbers());
        context.put("threshold", event.threshold());
        context.put("windowHours", event.windowHours());
        context.put("channel", event.channel().name());
        try {
            alerts.raiseOnce(ALERT_PREFIX + event.callingCode() + "_" + LocalDate.now(ZoneOffset.UTC),
                    "CRITICAL", detail, context);
        } catch (RuntimeException e) {
            log.error("Alerte back-office impossible pour la rafale de codes SMS vers +{}",
                    event.callingCode(), e);
        }
    }
}
