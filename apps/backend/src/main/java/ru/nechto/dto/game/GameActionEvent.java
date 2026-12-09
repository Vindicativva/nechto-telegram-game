package ru.nechto.dto.game;

import ru.nechto.model.Card;

import java.time.Instant;
import java.util.List;

/** Результат эффекта карты; закрытые сведения отправляются только указанному адресату. */
public record GameActionEvent(
        String event,
        Instant timestamp,
        String roomCode,
        String actorId,
        String targetId,
        String message,
        List<Card> cards
) {
    public GameActionEvent(String event, String roomCode, String actorId, String targetId,
                           String message, List<Card> cards) {
        this(event, Instant.now(), roomCode, actorId, targetId, message, cards == null ? List.of() : List.copyOf(cards));
    }
}
