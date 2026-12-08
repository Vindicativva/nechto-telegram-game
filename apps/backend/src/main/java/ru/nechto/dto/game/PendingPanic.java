package ru.nechto.dto.game;

import ru.nechto.model.CardName;

import java.util.List;
import java.util.Map;

/**
 * Контекст интерактивной карты паники, ожидающей решения от игрока или группы игроков.
 */
public record PendingPanic(
        String id,
        CardName panicCard,
        String actorId,
        List<String> validTargetIds,
        List<String> pendingResponderIds,
        List<String> chainParticipants,
        Map<String, Integer> chainSelections,
        int requiredCardsCount,
        long expiresAtMillis
) {
    public PendingPanic {
        validTargetIds = validTargetIds == null ? List.of() : List.copyOf(validTargetIds);
        pendingResponderIds = pendingResponderIds == null ? List.of() : List.copyOf(pendingResponderIds);
        chainParticipants = chainParticipants == null ? List.of() : List.copyOf(chainParticipants);
        chainSelections = chainSelections == null ? Map.of() : Map.copyOf(chainSelections);
    }

    /**
     * Возвращает идентификатор следующего ожидаемого отвечающего (для последовательных карт паники).
     *
     * @return Telegram ID игрока или {@code null}, если очередь пуста
     */
    public String currentResponderId() {
        return pendingResponderIds.isEmpty() ? null : pendingResponderIds.get(0);
    }
}
