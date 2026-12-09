package ru.nechto.dto.game;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import ru.nechto.model.EliminationReason;
import ru.nechto.model.PlayerRole;
import ru.nechto.model.VictoryCondition;
import ru.nechto.model.WinnerTeam;

import java.time.Instant;
import java.util.List;

/**
 * Итоговый результат завершённой игровой партии с раскрытием ролей всех участников (п. 4.2.9 ТЗ).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Результат завершения партии GAME_OVER")
public record GameOverResult(
        @Schema(description = "Код игровой комнаты", example = "X7K9M2")
        String roomCode,

        @Schema(description = "Победившая сторона", example = "HUMANS")
        WinnerTeam winnerTeam,

        @Schema(description = "Сработавшее условие победы", example = "THE_THING_ELIMINATED")
        VictoryCondition victoryCondition,

        @Schema(description = "Список Telegram ID победивших игроков")
        List<String> winnerPlayerIds,

        @Schema(description = "Раскрытые роли и финальные статусы всех участников")
        List<RevealedPlayerRole> revealedPlayers,

        @Schema(description = "Время завершения партии")
        Instant finishedAt
) {
    public GameOverResult {
        winnerPlayerIds = winnerPlayerIds == null ? List.of() : List.copyOf(winnerPlayerIds);
        revealedPlayers = revealedPlayers == null ? List.of() : List.copyOf(revealedPlayers);
    }

    /**
     * Раскрытая итоговая карточка участника после завершения игры.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RevealedPlayerRole(
            String telegramId,
            String displayName,
            PlayerRole role,
            boolean isAlive,
            EliminationReason eliminationReason
    ) {}
}
