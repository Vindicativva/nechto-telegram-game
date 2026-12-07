package ru.nechto.dto.game;

import java.util.List;

/** Cards drawn by Perseverance that the active player must resolve. */
public record PendingCardSelection(String playerId, List<Integer> cardIds) {
    public PendingCardSelection { cardIds = List.copyOf(cardIds); }
}
