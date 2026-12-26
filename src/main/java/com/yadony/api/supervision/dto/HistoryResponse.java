package com.yadony.api.supervision.dto;

import com.yadony.api.common.supervision.ExchangeView;

import java.util.List;

/** @param next à renvoyer dans {@code cursor} pour la page suivante, null à la fin */
public record HistoryResponse(boolean available, List<ExchangeView> exchanges, String next) {
}
