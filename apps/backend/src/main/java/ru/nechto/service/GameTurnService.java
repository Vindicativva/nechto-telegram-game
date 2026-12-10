package ru.nechto.service;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import ru.nechto.dto.game.ActiveGameState;
import ru.nechto.dto.game.GameActionEvent;
import ru.nechto.dto.game.GameOverEvent;
import ru.nechto.dto.game.GameOverResult;
import ru.nechto.dto.game.GameStateEvent;
import ru.nechto.dto.game.PendingCardSelection;
import ru.nechto.dto.game.PendingDefense;
import ru.nechto.dto.game.PendingPanic;
import ru.nechto.dto.game.PlayerPrivateStateEvent;
import ru.nechto.dto.ws.GameActionMessage;
import ru.nechto.entity.RoomEntity;
import ru.nechto.exception.InvalidGameActionException;
import ru.nechto.model.Card;
import ru.nechto.model.CardName;
import ru.nechto.model.CardType;
import ru.nechto.model.ConnectionStatus;
import ru.nechto.model.EliminationReason;
import ru.nechto.model.PlayerRole;
import ru.nechto.model.RoomStatus;
import ru.nechto.model.TurnDirection;
import ru.nechto.model.TurnPhase;
import ru.nechto.model.VictoryCondition;
import ru.nechto.model.WinnerTeam;
import ru.nechto.repository.jpa.RoomJpaRepository;
import ru.nechto.websocket.RoomWebSocketBroadcaster;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Реализует ход, эффекты карт (действия, защита, препятствия, паника), выбывание, победу и реконнект. */
@Service
public class GameTurnService {
    private static final Logger log = LoggerFactory.getLogger(GameTurnService.class);

    private static final Set<CardName> DEFENSE_CARDS = Set.of(CardName.NO_BARBECUE, CardName.FEAR,
            CardName.IM_FINE_HERE, CardName.NO_THANKS, CardName.MISSED);

    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "game-defense-timeouts");
        thread.setDaemon(true);
        return thread;
    });

    private final GameStartService gameStartService;
    private final RoomWebSocketBroadcaster broadcaster;
    private final RoomJpaRepository roomJpaRepository;

    @Value("${nechto.game.defense-timeout-ms:15000}")
    private long defenseTimeoutMillis = 15_000;

    @Value("${nechto.game.reconnect-timeout:300s}")
    private Duration reconnectTimeout = Duration.ofMinutes(5);

    public GameTurnService(GameStartService gameStartService, RoomWebSocketBroadcaster broadcaster) {
        this(gameStartService, broadcaster, null);
    }

    @Autowired
    public GameTurnService(GameStartService gameStartService,
                           RoomWebSocketBroadcaster broadcaster,
                           @Autowired(required = false) RoomJpaRepository roomJpaRepository) {
        this.gameStartService = gameStartService;
        this.broadcaster = broadcaster;
        this.roomJpaRepository = roomJpaRepository;
    }

    public Duration getReconnectTimeout() {
        return reconnectTimeout;
    }

    public void setReconnectTimeout(Duration reconnectTimeout) {
        this.reconnectTimeout = reconnectTimeout;
    }

    @PreDestroy
    public void stopTimeouts() {
        timer.shutdownNow();
    }

    public void drawCard(String roomCode, String playerId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            ensureGameInProgress(state);
            validateTurnAndPhase(state, playerId, TurnPhase.DRAW_CARD);
            Card card = state.drawTopCard(new Random());
            if (card == null) throw invalid("Колода и стопка сброса пусты");
            if (card.isPanic()) {
                state.addToDiscard(card);
                notifyRoom(state, playerId, null, "Разыгрывается карта паники: " + card.getRussianName(), List.of(card));
                applyPanic(state, playerId, card);
            } else {
                state.addCard(playerId, card);
                state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);
                checkFourInfectionEliminations(state, List.of(playerId));
                advanceTurnIfCurrentPlayerEliminated(state, playerId);
            }
        }
        publish(state);
    }

    /** Legacy helper retained for clients that submit a phase-2 choice as one operation. */
    public void playOrDiscard(String roomCode, String playerId, int cardId) {
        discardCard(roomCode, playerId, cardId);
    }

    public void discardCard(String roomCode, String playerId, int cardId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            ensureGameInProgress(state);
            validateTurnAndPhase(state, playerId, TurnPhase.PLAY_OR_DISCARD);
            Card card = findCard(state.getHand(playerId), cardId);
            if (card == null) throw invalid("Карта не принадлежит игроку");
            if (card.isTheThing()) throw invalid("Карту «Нечто» нельзя сбросить");
            validateInfectionDiscard(state, playerId, card);
            state.addToDiscard(state.removeCard(playerId, cardId));
            state.setRemainingActions(Math.max(0, state.getRemainingActions() - 1));
            consumeAction(state, playerId);
            checkFourInfectionEliminations(state, List.of(playerId));
            advanceTurnIfCurrentPlayerEliminated(state, playerId);
        }
        publish(state);
    }

    public void playCard(String roomCode, String playerId, int cardId,
                         String targetPlayerId, Integer offeredCardId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            ensureGameInProgress(state);
            validateTurnAndPhase(state, playerId, TurnPhase.PLAY_OR_DISCARD);
            if (state.isQuarantined(playerId)) throw invalid("Игрок на карантине не может разыгрывать карты");
            Card card = findCard(state.getHand(playerId), cardId);
            if (card == null) throw invalid("Карта не принадлежит игроку");
            if (card.isTheThing() || card.isInfection() || card.isPanic()) {
                throw invalid("Эту карту нельзя разыграть как действие");
            }
            if (DEFENSE_CARDS.contains(card.name())) throw invalid("Карта защиты доступна только как реакция");
            validateActionRequest(state, playerId, card, targetPlayerId, offeredCardId);
            state.removeCard(playerId, cardId);
            state.setRemainingActions(Math.max(0, state.getRemainingActions() - 1));
            if (card.name() != CardName.QUARANTINE && card.name() != CardName.LOCKED_DOOR) {
                state.addToDiscard(card);
            }
            applyAction(state, playerId, card, targetPlayerId, offeredCardId);
            if (state.getStatus() == RoomStatus.IN_PROGRESS && state.getPendingDefense() == null
                    && state.getPendingCardSelection() == null && state.getPendingPanic() == null) {
                checkFourInfectionEliminations(state, List.of(playerId));
                advanceTurnIfCurrentPlayerEliminated(state, playerId);
            }
        }
        publish(state);
    }

    private void applyAction(ActiveGameState state, String actorId, Card card,
                             String targetId, Integer offeredCardId) {
        CardName name = card.name();
        switch (name) {
            case FLAMETHROWER -> {
                validateNeighborTarget(state, actorId, targetId, false);
                beginPending(state, actorId, targetId, name, null, false);
                notifyRoom(state, actorId, targetId, "Ожидается ответ картой «Никакого шашлыка!»", List.of());
            }
            case ANALYSIS -> {
                validateNeighborTarget(state, actorId, targetId, false);
                notifyPrivate(state, actorId, actorId, targetId, "Карты выбранного игрока", state.getHand(targetId));
                consumeAction(state, actorId);
            }
            case SUSPICION -> {
                validateNeighborTarget(state, actorId, targetId, false);
                List<Card> hand = state.getHand(targetId);
                if (hand.isEmpty()) throw invalid("У выбранного игрока нет карт");
                Card inspected = hand.get(new Random().nextInt(hand.size()));
                notifyPrivate(state, actorId, actorId, targetId, "Случайная карта игрока", List.of(inspected));
                consumeAction(state, actorId);
            }
            case WHISKEY -> {
                if (targetId != null && !targetId.equals(actorId)) throw invalid("Карту «Виски» можно сыграть только на себя");
                notifyRoom(state, actorId, actorId, "Карты игрока раскрыты", state.getHand(actorId));
                consumeAction(state, actorId);
            }
            case AXE -> {
                String target = targetId == null ? actorId : targetId;
                if (!target.equals(actorId) && !state.areNeighbors(actorId, target)) throw invalid("Топор действует на себя или соседа");
                if (target.equals(actorId)) {
                    Card removed = state.removeQuarantine(target);
                    if (removed != null) state.addToDiscard(removed);
                } else {
                    Card removed = state.hasDoorBetween(actorId, target)
                            ? state.removeDoorBetween(actorId, target) : state.removeQuarantine(target);
                    if (removed != null) state.addToDiscard(removed);
                }
                consumeAction(state, actorId);
            }
            case QUARANTINE -> {
                String target = targetId == null ? actorId : targetId;
                if (!target.equals(actorId)) validateNeighborTarget(state, actorId, target, false);
                state.markQuarantined(target, 3, actorId.equals(target), card);
                consumeAction(state, actorId);
            }
            case LOCKED_DOOR -> {
                validateNeighborTarget(state, actorId, targetId, false);
                if (!state.addDoorBetween(actorId, targetId, card)) throw invalid("Между этими местами уже есть дверь");
                consumeAction(state, actorId);
            }
            case PERSEVERANCE -> beginPerseverance(state, actorId);
            case LOOK_AROUND -> {
                state.setTurnDirection(state.getTurnDirection() == TurnDirection.CLOCKWISE
                        ? TurnDirection.COUNTER_CLOCKWISE : TurnDirection.CLOCKWISE);
                consumeAction(state, actorId);
            }
            case CHANGE_PLACES -> {
                validateNeighborTarget(state, actorId, targetId, false);
                if (state.isQuarantined(targetId) || state.hasDoorBetween(actorId, targetId)) {
                    throw invalid("Пересадка заблокирована карантином или дверью");
                }
                beginPending(state, actorId, targetId, name, null, false);
                notifyRoom(state, actorId, targetId, "Ожидается ответ картой «Мне и здесь неплохо»", List.of());
            }
            case RUN_AWAY -> {
                validateLivingTarget(state, actorId, targetId);
                if (state.isQuarantined(targetId)) throw invalid("Игрок на карантине не может пересесть");
                beginPending(state, actorId, targetId, name, null, false);
                notifyRoom(state, actorId, targetId, "Ожидается ответ картой «Мне и здесь неплохо»", List.of());
            }
            case SEDUCTION -> {
                validateLivingTarget(state, actorId, targetId);
                if (state.isQuarantined(targetId) || state.isQuarantined(actorId)) throw invalid("Обмен запрещён карантином");
                if (offeredCardId == null) throw invalid("Укажите карту для предложения обмена");
                Card offered = findCard(state.getHand(actorId), offeredCardId);
                if (offered == null) throw invalid("Предлагаемая карта не принадлежит игроку");
                validateExchangeCard(state, actorId, offered);
                beginPending(state, actorId, targetId, name, offeredCardId, true);
                notifyRoom(state, actorId, targetId, "Ожидается ответ на предложение обмена", List.of());
            }
            default -> throw invalid("Неизвестная карта действия");
        }
    }

    private void validateActionRequest(ActiveGameState state, String actorId, Card card,
                                       String targetId, Integer offeredCardId) {
        switch (card.name()) {
            case FLAMETHROWER, ANALYSIS, SUSPICION, CHANGE_PLACES, LOCKED_DOOR ->
                    validateNeighborTarget(state, actorId, targetId, false);
            case QUARANTINE -> {
                String target = targetId == null ? actorId : targetId;
                if (!target.equals(actorId)) validateNeighborTarget(state, actorId, target, false);
                if (state.isQuarantined(target)) throw invalid("Игрок уже находится на карантине");
            }
            case AXE -> {
                String target = targetId == null ? actorId : targetId;
                if (!target.equals(actorId) && !state.areNeighbors(actorId, target)) throw invalid("Топор действует на себя или соседа");
            }
            case WHISKEY -> {
                if (targetId != null && !targetId.equals(actorId)) throw invalid("Карту «Виски» можно сыграть только на себя");
            }
            case RUN_AWAY -> {
                validateLivingTarget(state, actorId, targetId);
                if (state.isQuarantined(targetId)) throw invalid("Игрок на карантине не может пересесть");
            }
            case SEDUCTION -> {
                validateLivingTarget(state, actorId, targetId);
                if (state.isQuarantined(targetId)) throw invalid("Обмен запрещён карантином");
                if (offeredCardId == null) throw invalid("Укажите карту для предложения обмена");
                Card offered = findCard(state.getHand(actorId), offeredCardId);
                if (offered == null) throw invalid("Предлагаемая карта не принадлежит игроку");
                validateExchangeCard(state, actorId, offered);
            }
            default -> { }
        }
        if (card.name() == CardName.SUSPICION && state.getHand(targetId).isEmpty()) {
            throw invalid("У выбранного игрока нет карт");
        }
        if (card.name() == CardName.LOCKED_DOOR && state.hasDoorBetween(actorId, targetId)) {
            throw invalid("Между этими местами уже есть дверь");
        }
    }

    // ==================== 12 КАРТ ПАНИКИ (ТЗ 4.2.5.5) ====================

    private void applyPanic(ActiveGameState state, String actorId, Card card) {
        switch (card.name()) {
            case OLD_ROPES -> {
                for (Card removed : state.removeAllQuarantines()) {
                    state.addToDiscard(removed);
                }
                notifyRoom(state, actorId, null, "«Старые верёвки»: все карты Карантина сброшены", List.of());
                state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
            }
            case THREE_FOUR -> {
                for (Card removed : state.removeAllDoors()) {
                    state.addToDiscard(removed);
                }
                notifyRoom(state, actorId, null, "«…Три, четыре…»: все Заколоченные двери сброшены", List.of());
                state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
            }
            case OOPS -> {
                notifyRoom(state, actorId, actorId, "«Чупс!»: карты игрока раскрыты всем", state.getHand(actorId));
                state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
            }
            case IS_THIS_A_PARTY -> {
                for (Card removed : state.removeAllQuarantines()) {
                    state.addToDiscard(removed);
                }
                for (Card removed : state.removeAllDoors()) {
                    state.addToDiscard(removed);
                }
                List<String> living = state.getLivingPlayersInDirection(actorId);
                for (int i = 0; i + 1 < living.size(); i += 2) {
                    state.swapSeats(living.get(i), living.get(i + 1));
                }
                state.setCurrentTurnIndex(state.getPosition(actorId));
                notifyRoom(state, actorId, null, "«И это вы называете вечеринкой?»: препятствия сброшены, игроки поменялись местами", List.of());
                state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
            }
            case ONE_TWO -> {
                if (state.isQuarantined(actorId)) {
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    return;
                }
                Set<String> candidates = new LinkedHashSet<>();
                String right3 = state.getLivingNeighborInDirection(actorId, 1, 3);
                String left3 = state.getLivingNeighborInDirection(actorId, -1, 3);
                if (right3 != null && !right3.equals(actorId) && !state.isQuarantined(right3)) {
                    candidates.add(right3);
                }
                if (left3 != null && !left3.equals(actorId) && !state.isQuarantined(left3)) {
                    candidates.add(left3);
                }
                if (candidates.isEmpty()) {
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    return;
                }
                beginPendingPanic(state, CardName.ONE_TWO, actorId, new ArrayList<>(candidates), List.of(actorId), List.of(), Map.of(), 0);
            }
            case GET_OUT -> {
                if (state.isQuarantined(actorId)) {
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    return;
                }
                List<String> candidates = state.getSeatingOrder().stream()
                        .filter(pid -> !pid.equals(actorId) && state.isAlive(pid) && !state.isQuarantined(pid))
                        .toList();
                if (candidates.isEmpty()) {
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    return;
                }
                beginPendingPanic(state, CardName.GET_OUT, actorId, candidates, List.of(actorId), List.of(), Map.of(), 0);
            }
            case FORGETFULNESS -> {
                int required = Math.min(3, countDiscardableCards(state, actorId));
                if (required == 0) {
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    return;
                }
                beginPendingPanic(state, CardName.FORGETFULNESS, actorId, List.of(), List.of(actorId), List.of(), Map.of(), required);
            }
            case BLIND_DATE -> {
                if (countDiscardableCards(state, actorId) == 0) {
                    finishTurn(state, actorId);
                    return;
                }
                beginPendingPanic(state, CardName.BLIND_DATE, actorId, List.of(), List.of(actorId), List.of(), Map.of(), 1);
            }
            case LETS_BE_FRIENDS -> {
                if (state.isQuarantined(actorId) || !hasAnyExchangeableCard(state, actorId)) {
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    return;
                }
                List<String> candidates = state.getSeatingOrder().stream()
                        .filter(pid -> !pid.equals(actorId) && state.isAlive(pid) && !state.isQuarantined(pid))
                        .toList();
                if (candidates.isEmpty()) {
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    return;
                }
                beginPendingPanic(state, CardName.LETS_BE_FRIENDS, actorId, candidates, List.of(actorId), List.of(), Map.of(), 1);
            }
            case JUST_BETWEEN_US -> {
                if (state.isQuarantined(actorId)) {
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    return;
                }
                List<String> candidates = state.getSeatingOrder().stream()
                        .filter(pid -> state.areNeighbors(actorId, pid) && !state.isQuarantined(pid)
                                && !state.hasDoorBetween(actorId, pid))
                        .toList();
                if (candidates.isEmpty()) {
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    return;
                }
                beginPendingPanic(state, CardName.JUST_BETWEEN_US, actorId, candidates, List.of(actorId), List.of(), Map.of(), 0);
            }
            case CONFESSION_TIME -> {
                List<String> orderedLiving = state.getLivingPlayersInDirection(actorId);
                if (orderedLiving.isEmpty()) {
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    return;
                }
                beginPendingPanic(state, CardName.CONFESSION_TIME, actorId, List.of(), orderedLiving, List.of(), Map.of(), 0);
            }
            case CHAIN_REACTION -> {
                List<String> participants = state.getLivingPlayersInDirection(actorId).stream()
                        .filter(pid -> !state.isQuarantined(pid))
                        .toList();
                if (participants.size() < 2) {
                    finishTurn(state, actorId);
                    return;
                }
                beginPendingPanic(state, CardName.CHAIN_REACTION, actorId, List.of(), participants, participants, Map.of(), 1);
            }
            default -> state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
        }
    }

    public void resolvePanic(String roomCode, String playerId, GameActionMessage message) {
        GameActionMessage msg = message != null ? message : new GameActionMessage();
        resolvePanic(roomCode, playerId, msg.getTargetTelegramId(), msg.getCardId(), msg.getCardIds(), msg.getReveal(),
                msg.getRequestId());
    }

    public void resolvePanic(String roomCode, String playerId, String targetPlayerId,
                             Integer cardId, List<Integer> cardIds, Boolean reveal) {
        resolvePanic(roomCode, playerId, targetPlayerId, cardId, cardIds, reveal, null);
    }

    private void resolvePanic(String roomCode, String playerId, String targetPlayerId,
                              Integer cardId, List<Integer> cardIds, Boolean reveal, String requestId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            ensureGameInProgress(state);
            PendingPanic pending = state.getPendingPanic();
            if (pending == null || state.getTurnPhase() != TurnPhase.AWAITING_PANIC) {
                throw invalid("Сейчас не ожидается решение по карте паники");
            }
            if (requestId != null && !requestId.equals(pending.id())) {
                throw invalid("Запрос на решение по карте паники уже устарел");
            }
            if (playerId == null || !state.isAlive(playerId)) {
                throw invalid("Некорректный игрок");
            }

            switch (pending.panicCard()) {
                case ONE_TWO, GET_OUT -> {
                    requirePanicActor(pending, playerId);
                    if (targetPlayerId == null || !pending.validTargetIds().contains(targetPlayerId)) {
                        throw invalid("Выбрана недопустимая цель для смены места");
                    }
                    state.swapSeats(playerId, targetPlayerId);
                    state.setCurrentTurnIndex(state.getPosition(playerId));
                    state.setPendingPanic(null);
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    notifyRoom(state, playerId, targetPlayerId, "Игроки поменялись местами по карте паники", List.of());
                }
                case FORGETFULNESS -> {
                    requirePanicActor(pending, playerId);
                    List<Integer> chosenIds = cardIds != null ? cardIds
                            : (cardId != null ? List.of(cardId) : List.of());
                    if (chosenIds.size() != pending.requiredCardsCount()
                            || new HashSet<>(chosenIds).size() != chosenIds.size()) {
                        throw invalid("Необходимо выбрать ровно " + pending.requiredCardsCount() + " различных карт(ы)");
                    }
                    List<Card> toDiscard = validateMultipleDiscard(state, playerId, chosenIds);
                    for (Card c : toDiscard) {
                        state.addToDiscard(state.removeCard(playerId, c.id()));
                    }
                    for (int i = 0; i < toDiscard.size(); i++) {
                        drawReplacementEvent(state, playerId);
                    }
                    state.setPendingPanic(null);
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    checkFourInfectionEliminations(state, List.of(playerId));
                    advanceTurnIfCurrentPlayerEliminated(state, playerId);
                }
                case BLIND_DATE -> {
                    requirePanicActor(pending, playerId);
                    Integer chosenId = cardId != null ? cardId
                            : (cardIds != null && !cardIds.isEmpty() ? cardIds.get(0) : null);
                    if (chosenId == null) throw invalid("Укажите карту для обмена с колодой");
                    validateMultipleDiscard(state, playerId, List.of(chosenId));
                    state.addToDiscard(state.removeCard(playerId, chosenId));
                    drawReplacementEvent(state, playerId);
                    state.setPendingPanic(null);
                    checkFourInfectionEliminations(state, List.of(playerId));
                    if (state.getStatus() == RoomStatus.IN_PROGRESS) {
                        finishTurn(state, playerId);
                    }
                }
                case LETS_BE_FRIENDS -> {
                    requirePanicActor(pending, playerId);
                    if (targetPlayerId == null || !pending.validTargetIds().contains(targetPlayerId)) {
                        throw invalid("Выбрана недопустимая цель для обмена");
                    }
                    if (cardId == null) throw invalid("Укажите карту для предложения обмена");
                    Card offered = findCard(state.getHand(playerId), cardId);
                    if (offered == null) throw invalid("Предлагаемая карта не принадлежит игроку");
                    validateExchangeCard(state, playerId, offered);
                    state.setPendingPanic(null);
                    beginPending(state, playerId, targetPlayerId, CardName.LETS_BE_FRIENDS, cardId, true);
                    notifyRoom(state, playerId, targetPlayerId, "«Давай дружить?»: предложено обменяться картой", List.of());
                }
                case JUST_BETWEEN_US -> {
                    requirePanicActor(pending, playerId);
                    if (targetPlayerId == null || !pending.validTargetIds().contains(targetPlayerId)) {
                        throw invalid("Выбрана недопустимая цель для показа карт");
                    }
                    state.setPendingPanic(null);
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    notifyPrivate(state, targetPlayerId, playerId, targetPlayerId,
                            "«Только между нами…»: карты игрока", state.getHand(playerId));
                    notifyRoom(state, playerId, targetPlayerId,
                            "«Только между нами…»: игрок показал свои карты выбранному соседу", List.of());
                }
                case CONFESSION_TIME -> {
                    if (!playerId.equals(pending.currentResponderId())) {
                        throw invalid("Сейчас очередь ответа другого игрока");
                    }
                    if (reveal == null) {
                        throw invalid("Укажите решение: раскрыть карты (reveal=true) или отказаться (reveal=false)");
                    }
                    if (reveal) {
                        List<Card> hand = state.getHand(playerId);
                        notifyRoom(state, playerId, playerId, "«Время признаний»: карты игрока раскрыты", hand);
                        if (hand.stream().anyMatch(Card::isInfection)) {
                            state.setPendingPanic(null);
                            state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                            notifyRoom(state, playerId, null, "«Время признаний» остановлено: обнаружена карта «Заражение!»", List.of());
                            return;
                        }
                    } else {
                        notifyRoom(state, playerId, null, "«Время признаний»: игрок отказался раскрывать карты", List.of());
                    }
                    List<String> remaining = new ArrayList<>(pending.pendingResponderIds());
                    remaining.remove(0);
                    if (remaining.isEmpty()) {
                        state.setPendingPanic(null);
                        state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    } else {
                        beginPendingPanic(state, CardName.CONFESSION_TIME, pending.actorId(), List.of(),
                                remaining, List.of(), Map.of(), 0);
                    }
                }
                case CHAIN_REACTION -> {
                    if (!pending.pendingResponderIds().contains(playerId)) {
                        throw invalid("Игрок уже выбрал карту или не участвует в цепочке");
                    }
                    if (cardId == null) throw invalid("Укажите карту для передачи следующему игроку");
                    Card chosen = findCard(state.getHand(playerId), cardId);
                    if (chosen == null) throw invalid("Выбранная карта не принадлежит игроку");
                    String recipientId = nextChainRecipient(pending.chainParticipants(), playerId);
                    validateExchangeCard(state, playerId, chosen);
                    validateInfectionReceiver(state, playerId, recipientId, chosen);

                    Map<String, Integer> selections = new LinkedHashMap<>(pending.chainSelections());
                    selections.put(playerId, cardId);
                    List<String> remaining = pending.pendingResponderIds().stream()
                            .filter(id -> !id.equals(playerId))
                            .toList();

                    if (remaining.isEmpty()) {
                        executeChainReactionTransfer(state, pending.chainParticipants(), selections);
                        state.setPendingPanic(null);
                        checkFourInfectionEliminations(state, pending.chainParticipants());
                        if (state.getStatus() == RoomStatus.IN_PROGRESS) {
                            finishTurn(state, pending.actorId());
                        }
                    } else {
                        state.setPendingPanic(new PendingPanic(
                                pending.id(), CardName.CHAIN_REACTION, pending.actorId(),
                                List.of(), remaining, pending.chainParticipants(), selections,
                                1, pending.expiresAtMillis()));
                    }
                }
                default -> throw invalid("Неподдерживаемая карта паники");
            }
        }
        publish(state);
    }

    private void executeChainReactionTransfer(ActiveGameState state, List<String> participants, Map<String, Integer> selections) {
        Map<String, Card> extracted = new LinkedHashMap<>();
        for (String sender : participants) {
            Integer chosenId = selections.get(sender);
            Card card = chosenId != null ? state.removeCard(sender, chosenId) : null;
            if (card == null) {
                throw invalid("Не найдена выбранная карта у игрока " + sender);
            }
            extracted.put(sender, card);
        }
        for (int i = 0; i < participants.size(); i++) {
            String sender = participants.get(i);
            String recipient = participants.get((i + 1) % participants.size());
            Card transferred = extracted.get(sender);
            state.addCard(recipient, transferred);
            applyInfectionOnTransfer(state, sender, recipient, transferred);
        }
        notifyRoom(state, state.getCurrentTurnPlayerId(), null,
                "«Цепная реакция»: все игроки одновременно передали по 1 карте", List.of());
    }

    private String nextChainRecipient(List<String> participants, String sender) {
        int idx = participants.indexOf(sender);
        if (idx < 0 || participants.size() < 2) throw invalid("Игрок не участвует в цепочке");
        return participants.get((idx + 1) % participants.size());
    }

    private void beginPendingPanic(ActiveGameState state, CardName panicCard, String actorId,
                                   List<String> validTargets, List<String> responders,
                                   List<String> chainParticipants, Map<String, Integer> selections,
                                   int requiredCardsCount) {
        String id = UUID.randomUUID().toString();
        PendingPanic pending = new PendingPanic(id, panicCard, actorId, validTargets, responders,
                chainParticipants, selections, requiredCardsCount,
                System.currentTimeMillis() + defenseTimeoutMillis);
        state.setPendingPanic(pending);
        state.setTurnPhase(TurnPhase.AWAITING_PANIC);
        timer.schedule(() -> resolvePanicTimeout(state.getRoomCode(), id), defenseTimeoutMillis, TimeUnit.MILLISECONDS);
    }

    private void resolvePanicTimeout(String roomCode, String pendingId) {
        ActiveGameState state = gameStartService.getActiveGame(normalizeCode(roomCode)).orElse(null);
        if (state == null) return;
        synchronized (state) {
            if (state.getStatus() != RoomStatus.IN_PROGRESS) return;
            PendingPanic pending = state.getPendingPanic();
            if (pending == null || !pending.id().equals(pendingId)) return;

            String actorId = pending.actorId();
            state.setPendingPanic(null);
            switch (pending.panicCard()) {
                case ONE_TWO, GET_OUT -> {
                    if (!pending.validTargetIds().isEmpty() && state.isAlive(actorId)) {
                        String target = pending.validTargetIds().get(0);
                        if (state.isAlive(target) && !state.isQuarantined(target)) {
                            state.swapSeats(actorId, target);
                            state.setCurrentTurnIndex(state.getPosition(actorId));
                        }
                    }
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                }
                case FORGETFULNESS -> {
                    List<Card> autoCards = selectDiscardableCards(state, actorId, pending.requiredCardsCount());
                    for (Card c : autoCards) {
                        state.addToDiscard(state.removeCard(actorId, c.id()));
                    }
                    for (int i = 0; i < autoCards.size(); i++) {
                        drawReplacementEvent(state, actorId);
                    }
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                    checkFourInfectionEliminations(state, List.of(actorId));
                    advanceTurnIfCurrentPlayerEliminated(state, actorId);
                }
                case BLIND_DATE -> {
                    List<Card> autoCards = selectDiscardableCards(state, actorId, 1);
                    if (!autoCards.isEmpty()) {
                        state.addToDiscard(state.removeCard(actorId, autoCards.get(0).id()));
                        drawReplacementEvent(state, actorId);
                    }
                    checkFourInfectionEliminations(state, List.of(actorId));
                    if (state.getStatus() == RoomStatus.IN_PROGRESS) {
                        finishTurn(state, actorId);
                    }
                }
                case LETS_BE_FRIENDS, JUST_BETWEEN_US, CONFESSION_TIME ->
                        state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                case CHAIN_REACTION -> {
                    Map<String, Integer> selections = new LinkedHashMap<>(pending.chainSelections());
                    boolean complete = true;
                    for (String responder : pending.pendingResponderIds()) {
                        String recipient = nextChainRecipient(pending.chainParticipants(), responder);
                        Optional<Card> legal = findFirstLegalChainCard(state, responder, recipient);
                        if (legal.isPresent()) {
                            selections.put(responder, legal.get().id());
                        } else {
                            complete = false;
                            break;
                        }
                    }
                    if (complete) {
                        executeChainReactionTransfer(state, pending.chainParticipants(), selections);
                        checkFourInfectionEliminations(state, pending.chainParticipants());
                    }
                    if (state.getStatus() == RoomStatus.IN_PROGRESS) {
                        finishTurn(state, actorId);
                    }
                }
                default -> state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
            }
        }
        publish(state);
    }

    private Optional<Card> findFirstLegalChainCard(ActiveGameState state, String sender, String recipient) {
        for (Card c : state.getHand(sender)) {
            try {
                validateExchangeCard(state, sender, c);
                validateInfectionReceiver(state, sender, recipient, c);
                return Optional.of(c);
            } catch (InvalidGameActionException ignored) {
                // Проверяем следующую карту
            }
        }
        return Optional.empty();
    }

    private void requirePanicActor(PendingPanic pending, String playerId) {
        if (!pending.actorId().equals(playerId)) {
            throw invalid("Сейчас решение принимает активный игрок хода");
        }
    }

    private int countDiscardableCards(ActiveGameState state, String playerId) {
        return selectDiscardableCards(state, playerId, Integer.MAX_VALUE).size();
    }

    private List<Card> selectDiscardableCards(ActiveGameState state, String playerId, int limit) {
        PlayerRole role = state.getRole(playerId);
        List<Card> hand = state.getHand(playerId);
        long infections = countInfections(hand);
        boolean keptMandatoryInfection = false;
        List<Card> result = new ArrayList<>();
        for (Card card : hand) {
            if (result.size() >= limit) break;
            if (card.isTheThing()) continue;
            if (role == PlayerRole.INFECTED && card.isInfection() && infections >= 1 && !keptMandatoryInfection) {
                keptMandatoryInfection = true;
                continue;
            }
            result.add(card);
        }
        return result;
    }

    private boolean hasAnyExchangeableCard(ActiveGameState state, String playerId) {
        for (Card card : state.getHand(playerId)) {
            try {
                validateExchangeCard(state, playerId, card);
                return true;
            } catch (InvalidGameActionException ignored) {
                // Проверяем следующую карту
            }
        }
        return false;
    }

    private List<Card> validateMultipleDiscard(ActiveGameState state, String playerId, List<Integer> chosenIds) {
        List<Card> toDiscard = new ArrayList<>(chosenIds.size());
        long discardedInfections = 0;
        for (Integer id : chosenIds) {
            if (id == null) throw invalid("Некорректный идентификатор карты");
            Card card = findCard(state.getHand(playerId), id);
            if (card == null) throw invalid("Карта не принадлежит игроку");
            if (card.isTheThing()) throw invalid("Карту «Нечто» нельзя сбросить");
            if (card.isInfection()) discardedInfections++;
            toDiscard.add(card);
        }
        if (state.getRole(playerId) == PlayerRole.INFECTED) {
            long totalInfections = countInfections(state.getHand(playerId));
            if (totalInfections - discardedInfections < 1) {
                throw invalid("Заражённый обязан удерживать минимум одну карту «Заражение!»");
            }
        }
        return toDiscard;
    }

    // ==================== УПОРСТВО, ОБМЕНЫ И ЗАЩИТА ====================

    private void beginPerseverance(ActiveGameState state, String actorId) {
        List<Card> drawn = new ArrayList<>();
        int maxDraws = state.getDrawPile().size() + state.getDiscardPile().size();
        for (int attempt = 0; attempt < maxDraws && drawn.size() < 3; attempt++) {
            Card card = state.drawTopCard(new Random());
            if (card == null) break;
            if (card.isPanic()) state.addToDiscard(card);
            else {
                state.addCard(actorId, card);
                drawn.add(card);
            }
        }
        if (drawn.isEmpty()) {
            consumeAction(state, actorId);
            return;
        }
        state.setPendingCardSelection(new PendingCardSelection(actorId, drawn.stream().map(Card::id).toList()));
        state.setTurnPhase(TurnPhase.AWAITING_SELECTION);
        notifyPrivate(state, actorId, actorId, null, "Выберите одну из карт «Упорство»", drawn);
    }

    public void selectPerseveranceCard(String roomCode, String playerId, int cardId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            ensureGameInProgress(state);
            PendingCardSelection selection = state.getPendingCardSelection();
            if (selection == null || !selection.playerId().equals(playerId)
                    || !selection.cardIds().contains(cardId)) throw invalid("Нет ожидающего выбора карты");
            for (int drawnId : selection.cardIds()) {
                if (drawnId != cardId) state.addToDiscard(state.removeCard(playerId, drawnId));
            }
            state.setPendingCardSelection(null);
            state.setRemainingActions(1);
            state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);
            checkFourInfectionEliminations(state, List.of(playerId));
            advanceTurnIfCurrentPlayerEliminated(state, playerId);
        }
        publish(state);
    }

    /** Starts the mandatory blind exchange with the next eligible player. */
    public void beginExchange(String roomCode, String playerId, int offeredCardId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            ensureGameInProgress(state);
            validateTurnAndPhase(state, playerId, TurnPhase.END_TURN_EXCHANGE);
            if (state.isQuarantined(playerId)) {
                finishTurn(state, playerId);
                return;
            }
            String targetId = nextPlayerId(state, playerId);
            if (targetId == null || state.hasDoorBetween(playerId, targetId) || state.isQuarantined(targetId)) {
                finishTurn(state, playerId);
                return;
            }
            Card offered = findCard(state.getHand(playerId), offeredCardId);
            if (offered == null) throw invalid("Предлагаемая карта не принадлежит игроку");
            validateExchangeCard(state, playerId, offered);
            beginPending(state, playerId, targetId, null, offeredCardId, true);
        }
        publish(state);
    }

    public void acceptExchange(String roomCode, String playerId, int cardId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            ensureGameInProgress(state);
            PendingDefense pending = requirePending(state, playerId, true);
            Card received = findCard(state.getHand(playerId), cardId);
            if (received == null) throw invalid("Выбранная карта не принадлежит игроку");
            boolean ignoreDoors = pending.actionCard() == CardName.SEDUCTION
                    || pending.actionCard() == CardName.LETS_BE_FRIENDS;
            applyExchange(state, pending.actorId(), pending.targetId(), pending.offeredCardId(), cardId, ignoreDoors);
            clearPending(state);
            completePostExchange(state, pending);
        }
        publish(state);
    }

    /** Compatibility entry point for older clients and existing unit tests. */
    public void exchangeCards(String roomCode, String playerId, int cardId,
                              String targetPlayerId, int targetCardId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            ensureGameInProgress(state);
            validateTurnAndPhase(state, playerId, TurnPhase.END_TURN_EXCHANGE);
            if (targetPlayerId == null || targetPlayerId.equals(playerId)
                    || !state.getSeatingOrder().contains(targetPlayerId) || !state.isAlive(targetPlayerId)) {
                throw invalid("Для обмена выберите другого активного игрока");
            }
            applyExchange(state, playerId, targetPlayerId, cardId, targetCardId, false);
            if (state.getStatus() == RoomStatus.IN_PROGRESS) {
                finishTurn(state, playerId);
            }
        }
        publish(state);
    }

    public void defend(String roomCode, String playerId, int defenseCardId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            ensureGameInProgress(state);
            PendingDefense pending = requirePending(state, playerId, false);
            Card defense = findCard(state.getHand(playerId), defenseCardId);
            if (defense == null || !DEFENSE_CARDS.contains(defense.name())) throw invalid("Карта защиты не принадлежит игроку");
            if (!isValidDefense(defense.name(), pending)) throw invalid("Эта карта защиты недоступна для текущего действия");
            if (state.isQuarantined(playerId)) throw invalid("Игрок на карантине не может разыграть защиту");
            state.removeCard(playerId, defenseCardId);
            state.addToDiscard(defense);
            drawReplacementEvent(state, playerId);
            checkFourInfectionEliminations(state, List.of(playerId));

            if (state.getStatus() != RoomStatus.IN_PROGRESS) {
                clearPending(state);
            } else {
                switch (defense.name()) {
                    case NO_BARBECUE, IM_FINE_HERE -> {
                        clearPending(state);
                        consumeAction(state, pending.actorId());
                    }
                    case FEAR, NO_THANKS -> {
                        if (defense.name() == CardName.FEAR && pending.offeredCardId() != null) {
                            Card shown = findCard(state.getHand(pending.actorId()), pending.offeredCardId());
                            notifyPrivate(state, playerId, pending.actorId(), playerId, "Отклонённая карта",
                                    shown == null ? List.of() : List.of(shown));
                        }
                        clearPending(state);
                        completePostExchange(state, pending);
                    }
                    case MISSED -> passExchange(state, pending);
                    default -> throw invalid("Неизвестная защита");
                }
            }
        }
        publish(state);
    }

    /**
     * Немедленно подтверждает и применяет ожидающее действие («Огнемёт», «Сматывай удочки!», «Меняемся местами!»)
     * без ожидания 15-секундного таймаута, если у цели нет карты защиты или она не желает её играть.
     */
    public void acceptAction(String roomCode, String playerId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            ensureGameInProgress(state);
            PendingDefense pending = state.getPendingDefense();
            if (pending == null || state.getTurnPhase() != TurnPhase.AWAITING_DEFENSE
                    || !pending.targetId().equals(playerId) || pending.exchange()) {
                throw invalid("Для игрока нет ожидающего действия");
            }
            clearPending(state);
            resolveAcceptedAction(state, pending);
        }
        publish(state);
    }

    private void resolveAcceptedAction(ActiveGameState state, PendingDefense pending) {
        if (pending.actionCard() == CardName.FLAMETHROWER) {
            eliminatePlayer(state, pending.targetId(), EliminationReason.FLAMETHROWER);
            if (state.getStatus() == RoomStatus.IN_PROGRESS) {
                consumeAction(state, pending.actorId());
            }
        } else if (pending.actionCard() == CardName.RUN_AWAY || pending.actionCard() == CardName.CHANGE_PLACES) {
            state.swapSeats(pending.actorId(), pending.targetId());
            state.setCurrentTurnIndex(state.getPosition(pending.actorId()));
            consumeAction(state, pending.actorId());
        }
    }

    private void completePostExchange(ActiveGameState state, PendingDefense pending) {
        if (state.getStatus() != RoomStatus.IN_PROGRESS) return;
        if (!state.isAlive(pending.actorId())) {
            finishTurn(state, pending.actorId());
            return;
        }
        if (pending.actionCard() == CardName.LETS_BE_FRIENDS) {
            state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
        } else {
            finishTurn(state, pending.actorId());
        }
    }

    private void passExchange(ActiveGameState state, PendingDefense pending) {
        String nextId = nextPlayerId(state, pending.targetId());
        clearPending(state);
        if (nextId == null || nextId.equals(pending.actorId())
                || state.isQuarantined(nextId) || hasDoorAlongPath(state, pending.actorId(), nextId)) {
            completePostExchange(state, pending);
            return;
        }
        beginPending(state, pending.actorId(), nextId, pending.actionCard(), pending.offeredCardId(), true);
    }

    private boolean hasDoorAlongPath(ActiveGameState state, String fromId, String toId) {
        int from = state.getPosition(fromId), to = state.getPosition(toId), size = state.getSeatingOrder().size();
        if (from < 0 || to < 0 || size == 0) return true;
        int step = state.getTurnDirection() == TurnDirection.COUNTER_CLOCKWISE ? -1 : 1;
        int position = from;
        while (position != to) {
            int next = Math.floorMod(position + step, size);
            String left = state.getSeatingOrder().get(position), right = state.getSeatingOrder().get(next);
            if (state.hasDoorBetween(left, right)) return true;
            position = next;
        }
        return false;
    }

    private void applyExchange(ActiveGameState state, String from, String to, int offeredId, int requestedId,
                               boolean ignoreDoors) {
        if (!state.isAlive(to) || state.isQuarantined(from) || state.isQuarantined(to)
                || (!ignoreDoors && hasDoorAlongPath(state, from, to))) throw invalid("Обмен заблокирован препятствием");
        Card offered = findCard(state.getHand(from), offeredId);
        Card requested = findCard(state.getHand(to), requestedId);
        if (offered == null || requested == null) throw invalid("Карта для обмена не принадлежит игроку");
        validateExchangeCard(state, from, offered);
        validateExchangeCard(state, to, requested);
        validateInfectionReceiver(state, from, to, offered);
        validateInfectionReceiver(state, to, from, requested);
        state.removeCard(from, offeredId);
        state.removeCard(to, requestedId);
        state.addCard(from, requested);
        state.addCard(to, offered);
        applyInfectionOnTransfer(state, from, to, offered);
        applyInfectionOnTransfer(state, to, from, requested);
        checkFourInfectionEliminations(state, List.of(from, to));
    }

    private void validateExchangeCard(ActiveGameState state, String from, Card card) {
        if (card.isTheThing()) throw invalid("Карту «Нечто» нельзя передать или обменять");
        if (card.type() != CardType.EVENT) throw invalid("Обмениваются только карты событий");
        if (card.isInfection()) validateInfectionTransfer(state, from, card);
    }

    private void validateInfectionTransfer(ActiveGameState state, String from, Card card) {
        PlayerRole role = state.getRole(from);
        if (role == PlayerRole.HUMAN) throw invalid("Человек не может передавать карту «Заражение!»");
        if (role == PlayerRole.INFECTED && countInfections(state.getHand(from)) <= 1) {
            throw invalid("Заражённый обязан удерживать минимум одну карту «Заражение!»");
        }
    }

    private void validateInfectionReceiver(ActiveGameState state, String from, String to, Card card) {
        if (card.isInfection() && state.getRole(from) == PlayerRole.INFECTED
                && state.getRole(to) != PlayerRole.THE_THING) {
            throw invalid("Заражённый может передать лишнюю карту «Заражение!» только игроку-Нечто");
        }
    }

    private void applyInfectionOnTransfer(ActiveGameState state, String from, String to, Card card) {
        if (card.isInfection() && state.getRole(from) == PlayerRole.THE_THING
                && state.getRole(to) == PlayerRole.HUMAN) state.setRole(to, PlayerRole.INFECTED);
    }

    private void validateInfectionDiscard(ActiveGameState state, String playerId, Card card) {
        if (card.isInfection() && state.getRole(playerId) == PlayerRole.INFECTED
                && countInfections(state.getHand(playerId)) <= 1) {
            throw invalid("Заражённый обязан удерживать минимум одну карту «Заражение!»");
        }
    }

    private void drawReplacementEvent(ActiveGameState state, String playerId) {
        int maxDraws = state.getDrawPile().size() + state.getDiscardPile().size();
        for (int attempt = 0; attempt < maxDraws; attempt++) {
            Card replacement = state.drawTopCard(new Random());
            if (replacement == null) return;
            if (replacement.isPanic()) state.addToDiscard(replacement);
            else {
                state.addCard(playerId, replacement);
                return;
            }
        }
    }

    private void beginPending(ActiveGameState state, String actorId, String targetId,
                              CardName actionCard, Integer offeredCardId, boolean exchange) {
        String id = UUID.randomUUID().toString();
        PendingDefense pending = new PendingDefense(id, actorId, targetId, actionCard, offeredCardId,
                exchange, System.currentTimeMillis() + defenseTimeoutMillis);
        state.setPendingDefense(pending);
        state.setTurnPhase(TurnPhase.AWAITING_DEFENSE);
        timer.schedule(() -> resolveTimeout(state.getRoomCode(), id), defenseTimeoutMillis, TimeUnit.MILLISECONDS);
    }

    private void resolveTimeout(String roomCode, String pendingId) {
        ActiveGameState state = gameStartService.getActiveGame(normalizeCode(roomCode)).orElse(null);
        if (state == null) return;
        synchronized (state) {
            if (state.getStatus() != RoomStatus.IN_PROGRESS) return;
            PendingDefense pending = state.getPendingDefense();
            if (pending == null || !pending.id().equals(pendingId)) return;
            clearPending(state);
            if (pending.exchange()) {
                List<Card> hand = state.getHand(pending.targetId());
                if (!hand.isEmpty()) {
                    Card chosen = hand.get(new Random().nextInt(hand.size()));
                    boolean ignoreDoors = pending.actionCard() == CardName.SEDUCTION
                            || pending.actionCard() == CardName.LETS_BE_FRIENDS;
                    try {
                        applyExchange(state, pending.actorId(), pending.targetId(), pending.offeredCardId(), chosen.id(),
                                ignoreDoors);
                    } catch (InvalidGameActionException ignored) {
                        // Invalidated by a concurrent state change; the timed-out offer ends without a trade.
                    }
                }
                completePostExchange(state, pending);
            } else {
                resolveAcceptedAction(state, pending);
            }
        }
        publish(state);
    }

    // ==================== ВЫБЫТИЕ (ТЗ 4.2.8) И УСЛОВИЯ ПОБЕДЫ (ТЗ 4.2.9) ====================

    private void checkFourInfectionEliminations(ActiveGameState state, Collection<String> candidates) {
        if (state.getStatus() == RoomStatus.FINISHED) return;
        List<String> toCheck = candidates != null ? new ArrayList<>(candidates) : new ArrayList<>(state.getSeatingOrder());
        for (String pid : toCheck) {
            if (!state.isAlive(pid)) continue;
            if (state.getRole(pid) == PlayerRole.THE_THING) continue;
            long infections = countInfections(state.getHand(pid));
            boolean inPlayPhaseWithExtraCard = pid.equals(state.getCurrentTurnPlayerId())
                    && state.getTurnPhase() == TurnPhase.PLAY_OR_DISCARD
                    && state.getHand(pid).size() > 4;
            if (infections >= 4 && !inPlayPhaseWithExtraCard) {
                eliminatePlayerInternal(state, pid, EliminationReason.FOUR_INFECTIONS);
            }
        }
        evaluateVictoryConditions(state);
    }

    private void eliminatePlayer(ActiveGameState state, String playerId, EliminationReason reason) {
        eliminatePlayerInternal(state, playerId, reason);
        evaluateVictoryConditions(state);
    }

    private void eliminatePlayerInternal(ActiveGameState state, String playerId, EliminationReason reason) {
        if (!state.isAlive(playerId)) return;
        for (Card card : new ArrayList<>(state.getHand(playerId))) {
            state.addToDiscard(state.removeCard(playerId, card.id()));
        }
        Card quarantine = state.removeQuarantine(playerId);
        if (quarantine != null) state.addToDiscard(quarantine);
        state.setAlive(playerId, false);
        state.setEliminationReason(playerId, reason);

        Card extraDoor = state.cleanupDuplicateDoorsAfterElimination(playerId);
        if (extraDoor != null) {
            state.addToDiscard(extraDoor);
        }

        String msg = switch (reason) {
            case FLAMETHROWER -> "Игрок выбыл из игры (сожжён Огнемётом)";
            case FOUR_INFECTIONS -> "Игрок выбыл из игры (накоплено 4 карты «Заражение!»)";
            case DISCONNECT_TIMEOUT -> "Игрок выбыл из игры (истёк 5-минутный таймаут переподключения)";
        };
        notifyRoom(state, null, playerId, msg, List.of());
    }

    /**
     * Проверяет все 3 условия завершения партии согласно п. 4.2.9 ТЗ.
     *
     * @return true, если сработало хотя бы одно условие победы и игра перешла в статус FINISHED
     */
    public boolean evaluateVictoryConditions(ActiveGameState state) {
        if (state.getStatus() == RoomStatus.FINISHED) return true;

        Optional<String> thingIdOpt = state.getRoles().entrySet().stream()
                .filter(e -> e.getValue() == PlayerRole.THE_THING)
                .map(Map.Entry::getKey)
                .findFirst();
        if (thingIdOpt.isEmpty()) {
            return false; // Сохраняет совместимость с изолированными тестами без карты Нечто
        }

        String thingId = thingIdOpt.get();

        // Условие 1: Нечто уничтожено / выбыло — победа Людей
        if (!state.isAlive(thingId)) {
            List<String> winners = state.getSeatingOrder().stream()
                    .filter(pid -> state.getRole(pid) == PlayerRole.HUMAN)
                    .toList();
            finishGame(state, WinnerTeam.HUMANS, VictoryCondition.THE_THING_ELIMINATED, winners);
            return true;
        }

        long aliveHumans = state.getSeatingOrder().stream()
                .filter(pid -> state.isAlive(pid) && state.getRole(pid) == PlayerRole.HUMAN)
                .count();
        long aliveInfected = state.getSeatingOrder().stream()
                .filter(pid -> state.isAlive(pid) && state.getRole(pid) == PlayerRole.INFECTED)
                .count();

        // Условие 2: Все выжившие заражены — совместная победа Нечто и Заражённых
        if (aliveHumans == 0 && aliveInfected > 0) {
            List<String> winners = state.getSeatingOrder().stream()
                    .filter(pid -> pid.equals(thingId)
                            || (state.isAlive(pid) && state.getRole(pid) == PlayerRole.INFECTED))
                    .toList();
            finishGame(state, WinnerTeam.THE_THING_AND_INFECTED, VictoryCondition.ALL_SURVIVORS_INFECTED, winners);
            return true;
        }

        // Условие 3: Нечто осталось единственным выжившим — единоличная победа Нечто
        if (aliveHumans == 0 && aliveInfected == 0) {
            finishGame(state, WinnerTeam.THE_THING, VictoryCondition.THE_THING_LAST_SURVIVOR, List.of(thingId));
            return true;
        }

        return false;
    }

    public void declareNoHumans(String roomCode, String playerId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            ensureGameInProgress(state);
            if (state.getRole(playerId) != PlayerRole.THE_THING || !state.isAlive(playerId)) {
                throw invalid("Объявить отсутствие людей может только Нечто, пока оно в игре");
            }
            if (!evaluateVictoryConditions(state)) {
                throw invalid("Условия победы пока не выполнены");
            }
        }
        publish(state);
    }

    private void finishGame(ActiveGameState state, WinnerTeam team, VictoryCondition condition, List<String> winners) {
        state.setStatus(RoomStatus.FINISHED);
        state.setTurnPhase(TurnPhase.GAME_OVER);
        state.setPendingDefense(null);
        state.setPendingCardSelection(null);
        state.setPendingPanic(null);

        List<GameOverResult.RevealedPlayerRole> revealed = new ArrayList<>();
        for (String pid : state.getSeatingOrder()) {
            revealed.add(new GameOverResult.RevealedPlayerRole(
                    pid,
                    state.getDisplayName(pid),
                    state.getRole(pid),
                    state.isAlive(pid),
                    state.getEliminationReason(pid)
            ));
        }

        Instant finishedAt = Instant.now();
        GameOverResult result = new GameOverResult(state.getRoomCode(), team, condition, winners, revealed, finishedAt);
        state.setGameOverResult(result);

        if (roomJpaRepository != null) {
            try {
                Optional<RoomEntity> roomOpt = roomJpaRepository.findByCode(state.getRoomCode());
                if (roomOpt.isPresent()) {
                    RoomEntity room = roomOpt.get();
                    room.setStatus(RoomStatus.FINISHED);
                    room.setUpdatedAt(finishedAt);
                    room.setLastActivityAt(finishedAt);
                    roomJpaRepository.save(room);
                }
            } catch (Exception e) {
                log.warn("Failed to persist FINISHED status for room {}", state.getRoomCode(), e);
            }
        }

        broadcaster.broadcastToRoom(state.getRoomCode(), GameOverEvent.of(result));
        log.info("Game finished in room {}: winnerTeam={}, condition={}, winners={}",
                state.getRoomCode(), team, condition, winners);
    }

    // ==================== 5-МИНУТНЫЙ РЕКОННЕКТ И ТАЙМАУТЫ (ТЗ 4.1.2.2) ====================

    /**
     * Фиксирует временное отключение игрока в активной партии (запуск 5-минутного окна реконнекта).
     */
    public void handlePlayerDisconnected(String roomCode, String playerId) {
        Optional<ActiveGameState> opt = gameStartService.getActiveGame(normalizeCode(roomCode));
        if (opt.isEmpty() || playerId == null) return;

        ActiveGameState state = opt.get();
        boolean updated = false;
        synchronized (state) {
            if (state.getStatus() == RoomStatus.IN_PROGRESS
                    && state.getSeatingOrder().contains(playerId)
                    && state.isAlive(playerId)) {
                state.markDisconnected(playerId, Instant.now());
                notifyRoom(state, playerId, null,
                        "Игрок отключился. У него есть 5 минут на переподключение", List.of());
                updated = true;
            }
        }
        if (updated) {
            publish(state);
        }
    }

    /**
     * Восстанавливает сетевой статус игрока в активной партии и отправляет ему актуальные состояния.
     */
    public void handlePlayerReconnected(String roomCode, String playerId) {
        Optional<ActiveGameState> opt = gameStartService.getActiveGame(normalizeCode(roomCode));
        if (opt.isEmpty() || playerId == null) return;

        ActiveGameState state = opt.get();
        synchronized (state) {
            if (!state.getSeatingOrder().contains(playerId)) {
                return;
            }
            if (state.getStatus() == RoomStatus.IN_PROGRESS && state.isAlive(playerId)) {
                boolean wasDisconnected = state.getConnectionStatus(playerId) == ConnectionStatus.DISCONNECTED;
                state.markReconnected(playerId);
                if (wasDisconnected) {
                    notifyRoom(state, playerId, null, "Игрок успешно переподключился к партии", List.of());
                }
            }
            broadcaster.broadcastGameState(state.getRoomCode(), GameStateEvent.of(state.toPublicGameState(List.of())));
            broadcaster.sendPrivateState(playerId, PlayerPrivateStateEvent.of(state.toPlayerPrivateState(playerId)));
            if (state.getGameOverResult() != null) {
                broadcaster.sendPrivateState(playerId, GameOverEvent.of(state.getGameOverResult()));
            }
        }
    }

    /**
     * Проверяет отключённых игроков активной партии на истечение 5-минутного таймаута.
     *
     * @return список ID игроков, выбывших из-за истечения таймаута
     */
    public List<String> checkAndProcessReconnectTimeouts(String roomCode, Duration timeout, Instant now) {
        Optional<ActiveGameState> opt = gameStartService.getActiveGame(normalizeCode(roomCode));
        if (opt.isEmpty()) return List.of();

        ActiveGameState state = opt.get();
        Duration effectiveTimeout = timeout != null ? timeout : reconnectTimeout;
        Instant effectiveNow = now != null ? now : Instant.now();
        Instant threshold = effectiveNow.minus(effectiveTimeout);

        List<String> eliminated = new ArrayList<>();
        synchronized (state) {
            if (state.getStatus() != RoomStatus.IN_PROGRESS) return List.of();
            for (String pid : state.getSeatingOrder()) {
                if (!state.isAlive(pid)) continue;
                if (state.getConnectionStatus(pid) == ConnectionStatus.DISCONNECTED) {
                    Instant disconnectedAt = state.getDisconnectedAt(pid);
                    if (disconnectedAt != null && !disconnectedAt.isAfter(threshold)) {
                        eliminatePlayer(state, pid, EliminationReason.DISCONNECT_TIMEOUT);
                        eliminated.add(pid);
                        if (state.getStatus() == RoomStatus.IN_PROGRESS) {
                            cleanupAfterDisconnectedElimination(state, pid);
                        }
                    }
                }
            }
        }
        if (!eliminated.isEmpty()) {
            publish(state);
        }
        return eliminated;
    }

    private void cleanupAfterDisconnectedElimination(ActiveGameState state, String pid) {
        PendingDefense defense = state.getPendingDefense();
        if (defense != null && (pid.equals(defense.actorId()) || pid.equals(defense.targetId()))) {
            clearPending(state);
            if (pid.equals(defense.actorId())) {
                finishTurn(state, pid);
                return;
            }
            if (defense.exchange()) {
                completePostExchange(state, defense);
                return;
            }
            consumeAction(state, defense.actorId());
        }

        PendingCardSelection selection = state.getPendingCardSelection();
        if (selection != null && pid.equals(selection.playerId())) {
            state.setPendingCardSelection(null);
            finishTurn(state, pid);
            return;
        }

        PendingPanic panic = state.getPendingPanic();
        if (panic != null && (pid.equals(panic.actorId()) || panic.pendingResponderIds().contains(pid))) {
            if (pid.equals(panic.actorId())) {
                state.setPendingPanic(null);
                finishTurn(state, pid);
                return;
            }
            List<String> remaining = panic.pendingResponderIds().stream()
                    .filter(id -> !id.equals(pid))
                    .toList();
            if (remaining.isEmpty()) {
                state.setPendingPanic(null);
                if (panic.panicCard() == CardName.CHAIN_REACTION) {
                    finishTurn(state, panic.actorId());
                } else {
                    state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                }
            } else {
                List<String> participants = panic.chainParticipants().stream()
                        .filter(id -> !id.equals(pid))
                        .toList();
                state.setPendingPanic(new PendingPanic(
                        panic.id(), panic.panicCard(), panic.actorId(),
                        panic.validTargetIds(), remaining, participants, panic.chainSelections(),
                        panic.requiredCardsCount(), panic.expiresAtMillis()));
            }
        }

        if (pid.equals(state.getCurrentTurnPlayerId())) {
            finishTurn(state, pid);
        }
    }

    /**
     * Фоновый шедулер: каждые 5 секунд проверяет 5-минутный таймаут реконнекта в активных партиях.
     */
    @Scheduled(fixedRate = 5000)
    public void processReconnectTimeouts() {
        Instant now = Instant.now();
        for (ActiveGameState state : gameStartService.getAllActiveGames()) {
            if (state.getStatus() == RoomStatus.IN_PROGRESS) {
                try {
                    checkAndProcessReconnectTimeouts(state.getRoomCode(), reconnectTimeout, now);
                } catch (Exception e) {
                    log.error("Failed to process reconnect timeouts for room {}", state.getRoomCode(), e);
                }
            }
        }
    }

    // ==================== ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ ====================

    private void advanceTurnIfCurrentPlayerEliminated(ActiveGameState state, String playerId) {
        if (state.getStatus() == RoomStatus.IN_PROGRESS
                && !state.isAlive(playerId)
                && playerId.equals(state.getCurrentTurnPlayerId())) {
            finishTurn(state, playerId);
        }
    }

    private void ensureGameInProgress(ActiveGameState state) {
        if (state.getStatus() == RoomStatus.FINISHED || state.getTurnPhase() == TurnPhase.GAME_OVER) {
            throw invalid("Партия уже завершена");
        }
    }

    private boolean isValidDefense(CardName defense, PendingDefense pending) {
        if (defense == CardName.NO_BARBECUE) return pending.actionCard() == CardName.FLAMETHROWER;
        if (defense == CardName.IM_FINE_HERE) return pending.actionCard() == CardName.RUN_AWAY
                || pending.actionCard() == CardName.CHANGE_PLACES;
        return pending.exchange();
    }

    private PendingDefense requirePending(ActiveGameState state, String playerId, boolean accept) {
        PendingDefense pending = state.getPendingDefense();
        if (pending == null || state.getTurnPhase() != TurnPhase.AWAITING_DEFENSE
                || !pending.targetId().equals(playerId)) throw invalid("Для игрока нет ожидающего ответа");
        if (accept && !pending.exchange()) throw invalid("Сейчас не ожидается обмен");
        return pending;
    }

    private void clearPending(ActiveGameState state) { state.setPendingDefense(null); }

    private void consumeAction(ActiveGameState state, String actorId) {
        state.setTurnPhase(state.getRemainingActions() > 0 && !state.isQuarantined(actorId)
                ? TurnPhase.PLAY_OR_DISCARD : TurnPhase.END_TURN_EXCHANGE);
    }

    private void finishTurn(ActiveGameState state, String actorId) {
        Card expiredQuarantine = state.finishPersonalTurn(actorId);
        if (expiredQuarantine != null) state.addToDiscard(expiredQuarantine);
        state.setCurrentTurnIndex(state.findNextActiveIndexAfter(actorId));
        state.setRemainingActions(1);
        state.setTurnPhase(TurnPhase.DRAW_CARD);
        state.setPendingDefense(null);
        state.setPendingPanic(null);
    }

    private void validateNeighborTarget(ActiveGameState state, String actorId, String targetId, boolean doorIgnored) {
        validateLivingTarget(state, actorId, targetId);
        if (!state.areNeighbors(actorId, targetId)) throw invalid("Карта действует только на соседнего игрока");
        if (state.isQuarantined(targetId)) throw invalid("Игрок на карантине нельзя выбрать целью");
        if (!doorIgnored && state.hasDoorBetween(actorId, targetId)) throw invalid("Дверь блокирует действие между игроками");
    }

    private void validateLivingTarget(ActiveGameState state, String actorId, String targetId) {
        if (targetId == null || targetId.equals(actorId) || !state.getSeatingOrder().contains(targetId)
                || !state.isAlive(targetId)) throw invalid("Выберите другого активного игрока");
    }

    private String nextPlayerId(ActiveGameState state, String playerId) {
        int next = state.findNextPlayerIndexAfter(playerId);
        return next < 0 ? null : state.getSeatingOrder().get(next);
    }

    private void validateTurnAndPhase(ActiveGameState state, String playerId, TurnPhase phase) {
        if (playerId == null || !playerId.equals(state.getCurrentTurnPlayerId())) throw invalid("Сейчас ход другого игрока");
        if (state.getTurnPhase() != phase) throw invalid("Действие недоступно в текущей фазе хода");
        if (!state.isAlive(playerId)) throw invalid("Выбывший игрок не может выполнять ход");
    }

    private ActiveGameState getState(String roomCode) {
        return gameStartService.getActiveGame(normalizeCode(roomCode))
                .orElseThrow(() -> invalid("Активная игра не найдена"));
    }

    private String normalizeCode(String roomCode) {
        return roomCode == null ? "" : roomCode.trim().toUpperCase(Locale.ROOT);
    }

    private void publish(ActiveGameState state) {
        broadcaster.broadcastGameState(state.getRoomCode(), GameStateEvent.of(state.toPublicGameState(List.of())));
        for (String playerId : state.getSeatingOrder()) {
            broadcaster.sendPrivateState(playerId, PlayerPrivateStateEvent.of(state.toPlayerPrivateState(playerId)));
        }
    }

    private void notifyPrivate(ActiveGameState state, String recipientId, String actorId,
                               String targetId, String message, List<Card> cards) {
        broadcaster.sendPrivateState(recipientId,
                new GameActionEvent("GAME_ACTION", state.getRoomCode(), actorId, targetId, message, cards));
    }

    private void notifyRoom(ActiveGameState state, String actorId, String targetId,
                            String message, List<Card> cards) {
        broadcaster.broadcastToRoom(state.getRoomCode(),
                new GameActionEvent("GAME_ACTION", state.getRoomCode(), actorId, targetId, message, cards));
    }

    private Card findCard(List<Card> hand, int cardId) {
        return hand.stream().filter(card -> card.id() == cardId).findFirst().orElse(null);
    }

    private long countInfections(List<Card> hand) { return hand.stream().filter(Card::isInfection).count(); }

    private InvalidGameActionException invalid(String message) { return new InvalidGameActionException(message); }
}
