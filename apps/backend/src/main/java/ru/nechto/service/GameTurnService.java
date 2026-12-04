package ru.nechto.service;

import org.springframework.stereotype.Service;
import ru.nechto.dto.game.ActiveGameState;
import ru.nechto.dto.game.GameStateEvent;
import ru.nechto.dto.game.PlayerPrivateStateEvent;
import ru.nechto.exception.InvalidGameActionException;
import ru.nechto.model.Card;
import ru.nechto.model.PlayerRole;
import ru.nechto.model.TurnPhase;
import ru.nechto.websocket.RoomWebSocketBroadcaster;

import java.util.List;
import java.util.Locale;
import java.util.Random;

/** Выполняет серверную валидацию и переходы фаз игрового хода. */
@Service
public class GameTurnService {
    private final GameStartService gameStartService;
    private final RoomWebSocketBroadcaster broadcaster;

    public GameTurnService(GameStartService gameStartService, RoomWebSocketBroadcaster broadcaster) {
        this.gameStartService = gameStartService;
        this.broadcaster = broadcaster;
    }

    public void drawCard(String roomCode, String playerId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            validateTurnAndPhase(state, playerId, TurnPhase.DRAW_CARD);
            Card card = state.drawTopCard(new Random());
            if (card == null) throw invalid("Колода и стопка сброса пусты");
            state.addCard(playerId, card);
            // Добор карты заражения сам по себе не меняет роль игрока.
            state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);
        }
        publish(state);
    }

    public void playOrDiscard(String roomCode, String playerId, int cardId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            validateTurnAndPhase(state, playerId, TurnPhase.PLAY_OR_DISCARD);
            Card card = findCard(state.getHand(playerId), cardId);
            if (card == null) throw invalid("Карта не принадлежит игроку");
            if (card.isTheThing()) throw invalid("Карту «Нечто» нельзя разыграть или сбросить");
            if (card.isInfection() && state.getRole(playerId) == PlayerRole.INFECTED
                    && countInfections(state.getHand(playerId)) <= 1) {
                throw invalid("Заражённый обязан удерживать минимум одну карту «Заражение!»");
            }
            Card removed = state.removeCard(playerId, cardId);
            state.addToDiscard(removed);
            state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
        }
        publish(state);
    }

    public void exchangeCards(String roomCode, String playerId, int cardId,
                              String targetPlayerId, int targetCardId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            validateTurnAndPhase(state, playerId, TurnPhase.END_TURN_EXCHANGE);
            if (targetPlayerId == null || targetPlayerId.equals(playerId)
                    || !state.getSeatingOrder().contains(targetPlayerId) || !state.isAlive(targetPlayerId)) {
                throw invalid("Для обмена выберите другого активного игрока");
            }
            Card offered = findCard(state.getHand(playerId), cardId);
            Card requested = findCard(state.getHand(targetPlayerId), targetCardId);
            if (offered == null) throw invalid("Передаваемая карта не принадлежит игроку");
            if (requested == null) throw invalid("Обмениваемая карта не принадлежит выбранному игроку");
            if (offered.isTheThing() || requested.isTheThing()) {
                throw invalid("Карту «Нечто» нельзя передавать другому игроку");
            }
            validateInfectionTransfer(state, playerId, targetPlayerId, offered);
            validateInfectionTransfer(state, targetPlayerId, playerId, requested);

            state.removeCard(playerId, cardId);
            state.removeCard(targetPlayerId, targetCardId);
            state.addCard(playerId, requested);
            state.addCard(targetPlayerId, offered);
            if (offered.isInfection() && state.getRole(playerId) == PlayerRole.THE_THING
                    && state.getRole(targetPlayerId) == PlayerRole.HUMAN) {
                state.setRole(targetPlayerId, PlayerRole.INFECTED);
            }
            if (requested.isInfection() && state.getRole(targetPlayerId) == PlayerRole.THE_THING
                    && state.getRole(playerId) == PlayerRole.HUMAN) {
                state.setRole(playerId, PlayerRole.INFECTED);
            }
            state.setCurrentTurnIndex(state.nextActiveTurnIndex());
            state.setTurnPhase(TurnPhase.DRAW_CARD);
        }
        publish(state);
    }

    private void validateInfectionTransfer(ActiveGameState state, String from, String to, Card card) {
        if (!card.isInfection()) return;
        PlayerRole fromRole = state.getRole(from);
        if (fromRole == PlayerRole.HUMAN) throw invalid("Человек не может передавать карту «Заражение!»");
        if (fromRole == PlayerRole.INFECTED) {
            if (state.getRole(to) != PlayerRole.THE_THING) {
                throw invalid("Заражённый может передать лишнюю карту «Заражение!» только игроку-Нечто");
            }
            if (countInfections(state.getHand(from)) <= 1) {
                throw invalid("Заражённый обязан удерживать минимум одну карту «Заражение!»");
            }
        }
    }

    private void validateTurnAndPhase(ActiveGameState state, String playerId, TurnPhase phase) {
        if (playerId == null || !playerId.equals(state.getCurrentTurnPlayerId())) {
            throw invalid("Сейчас ход другого игрока");
        }
        if (state.getTurnPhase() != phase) throw invalid("Действие недоступно в текущей фазе хода");
        if (!state.isAlive(playerId)) throw invalid("Выбывший игрок не может выполнять ход");
    }

    private ActiveGameState getState(String roomCode) {
        return gameStartService.getActiveGame(roomCode == null ? "" : roomCode.trim().toUpperCase(Locale.ROOT))
                .orElseThrow(() -> invalid("Активная игра не найдена"));
    }

    private void publish(ActiveGameState state) {
        broadcaster.broadcastGameState(state.getRoomCode(), GameStateEvent.of(state.toPublicGameState(List.of())));
        for (String playerId : state.getSeatingOrder()) {
            broadcaster.sendPrivateState(playerId, PlayerPrivateStateEvent.of(state.toPlayerPrivateState(playerId)));
        }
    }

    private Card findCard(List<Card> hand, int cardId) {
        return hand.stream().filter(card -> card.id() == cardId).findFirst().orElse(null);
    }

    private long countInfections(List<Card> hand) {
        return hand.stream().filter(Card::isInfection).count();
    }

    private InvalidGameActionException invalid(String message) {
        return new InvalidGameActionException(message);
    }
}
