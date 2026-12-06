package com.yadony.api.externalparcels;

import com.yadony.api.common.i18n.Messages;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Historique d'un colis hors Yadony avec ses libellés localisés, partagé par la page publique {@code /c/{token}} et
 * « Mes colis » : une seule lecture des étapes, un seul jeu de libellés ({@code externalparcel.page.event.*}).
 */
@Component
public class ExternalParcelTimeline {

    /** Une étape : type, libellé dans la langue demandée, instant (UTC). */
    public record Entry(String type, String label, LocalDateTime at) {}

    private final ExternalParcelEventRepository events;

    public ExternalParcelTimeline(ExternalParcelEventRepository events) {
        this.events = events;
    }

    /** Les étapes du colis, de la plus ancienne à la plus récente. */
    public List<Entry> of(UUID parcelId, Messages messages) {
        return events.findByExternalParcelIdOrderByOccurredAtAsc(parcelId).stream()
                .map(e -> new Entry(e.getType().name(),
                        messages.get("externalparcel.page.event." + e.getType().name()), e.getOccurredAt()))
                .toList();
    }
}
