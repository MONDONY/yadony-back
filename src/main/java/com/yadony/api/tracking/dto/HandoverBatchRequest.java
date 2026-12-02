package com.yadony.api.tracking.dto;

import java.time.LocalDateTime;

/**
 * Corps facultatif de {@code POST /tracking/announcements/{id}/handover-to-carrier} : l'heure hors ligne du geste
 * quand le lot a été mis en file sans réseau (spec §7), rejetée si elle dépasse l'heure serveur de plus de 5 minutes.
 */
public record HandoverBatchRequest(LocalDateTime offlineTimestamp) {
}
