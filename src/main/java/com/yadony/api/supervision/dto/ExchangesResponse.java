package com.yadony.api.supervision.dto;

import com.yadony.api.common.supervision.ExchangeView;

import java.time.Instant;
import java.util.List;

/**
 * @param startedAt change après un redémarrage : la page repart alors d'une liste vide
 * @param revision  à renvoyer dans {@code after} au prochain appel
 */
public record ExchangesResponse(Instant startedAt, long revision, List<ExchangeView> exchanges) {
}
