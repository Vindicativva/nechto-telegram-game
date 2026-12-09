package ru.nechto.dto.game;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import ru.nechto.model.VictoryCondition;
import ru.nechto.model.WinnerTeam;

import java.time.Instant;
import java.util.List;

/**
 * WebSocket-событие GAME_OVER, рассылаемое в /topic/room/{code} при срабатывании любого условия победы (п. 4.2.9 ТЗ).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Событие завершения партии GAME_OVER")
public class GameOverEvent {

    @Schema(description = "Тип события", example = "GAME_OVER")
    private String event = "GAME_OVER";

    @Schema(description = "Алиас типа события", example = "GAME_OVER")
    private String type = "GAME_OVER";

    @Schema(description = "Временная метка события")
    private Instant timestamp = Instant.now();

    @Schema(description = "Итоговые данные партии")
    private GameOverResult data;

    public GameOverEvent() {
    }

    public GameOverEvent(GameOverResult data) {
        this.data = data;
        this.timestamp = Instant.now();
    }

    public static GameOverEvent of(GameOverResult data) {
        return new GameOverEvent(data);
    }

    public String getEvent() {
        return event;
    }

    public void setEvent(String event) {
        this.event = event;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public Instant getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(Instant timestamp) {
        this.timestamp = timestamp;
    }

    public GameOverResult getData() {
        return data;
    }

    public void setData(GameOverResult data) {
        this.data = data;
    }

    @JsonProperty("roomCode")
    public String getRoomCode() {
        return data != null ? data.roomCode() : null;
    }

    @JsonProperty("winnerTeam")
    public WinnerTeam getWinnerTeam() {
        return data != null ? data.winnerTeam() : null;
    }

    @JsonProperty("victoryCondition")
    public VictoryCondition getVictoryCondition() {
        return data != null ? data.victoryCondition() : null;
    }

    @JsonProperty("winnerPlayerIds")
    public List<String> getWinnerPlayerIds() {
        return data != null ? data.winnerPlayerIds() : List.of();
    }

    @JsonProperty("revealedPlayers")
    public List<GameOverResult.RevealedPlayerRole> getRevealedPlayers() {
        return data != null ? data.revealedPlayers() : List.of();
    }

    @JsonProperty("finishedAt")
    public Instant getFinishedAt() {
        return data != null ? data.finishedAt() : null;
    }
}
