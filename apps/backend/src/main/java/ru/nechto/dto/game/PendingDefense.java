package ru.nechto.dto.game;

import ru.nechto.model.CardName;

/** Контекст действия, ожидающего ответа защитой или таймаута. */
public record PendingDefense(
        String id,
        String actorId,
        String targetId,
        CardName actionCard,
        Integer offeredCardId,
        boolean exchange,
        long expiresAtMillis
) {}
