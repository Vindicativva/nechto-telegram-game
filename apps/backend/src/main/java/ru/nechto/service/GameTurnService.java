package ru.nechto.service;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.nechto.dto.game.ActiveGameState;
import ru.nechto.dto.game.GameActionEvent;
import ru.nechto.dto.game.GameStateEvent;
import ru.nechto.dto.game.PendingCardSelection;
import ru.nechto.dto.game.PendingDefense;
import ru.nechto.dto.game.PlayerPrivateStateEvent;
import ru.nechto.exception.InvalidGameActionException;
import ru.nechto.model.Card;
import ru.nechto.model.CardName;
import ru.nechto.model.CardType;
import ru.nechto.model.PlayerRole;
import ru.nechto.model.TurnDirection;
import ru.nechto.model.TurnPhase;
import ru.nechto.websocket.RoomWebSocketBroadcaster;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Реализует ход, эффекты карт, защитные окна и динамику мест за столом. */
@Service
public class GameTurnService {
    private static final Set<CardName> DEFENSE_CARDS = Set.of(CardName.NO_BARBECUE, CardName.FEAR,
            CardName.IM_FINE_HERE, CardName.NO_THANKS, CardName.MISSED);
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "game-defense-timeouts");
        thread.setDaemon(true);
        return thread;
    });

    private final GameStartService gameStartService;
    private final RoomWebSocketBroadcaster broadcaster;

    @Value("${nechto.game.defense-timeout-ms:15000}")
    private long defenseTimeoutMillis = 15_000;

    public GameTurnService(GameStartService gameStartService, RoomWebSocketBroadcaster broadcaster) {
        this.gameStartService = gameStartService;
        this.broadcaster = broadcaster;
    }

    @PreDestroy
    public void stopTimeouts() {
        timer.shutdownNow();
    }

    public void drawCard(String roomCode, String playerId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            validateTurnAndPhase(state, playerId, TurnPhase.DRAW_CARD);
            Card card = state.drawTopCard(new Random());
            if (card == null) throw invalid("Колода и стопка сброса пусты");
            if (card.isPanic()) {
                state.addToDiscard(card);
                state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
                notifyRoom(state, playerId, null, "Карта паники немедленно сброшена", List.of());
            } else {
                state.addCard(playerId, card);
                state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);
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
            validateTurnAndPhase(state, playerId, TurnPhase.PLAY_OR_DISCARD);
            Card card = findCard(state.getHand(playerId), cardId);
            if (card == null) throw invalid("Карта не принадлежит игроку");
            if (card.isTheThing()) throw invalid("Карту «Нечто» нельзя сбросить");
            if (DEFENSE_CARDS.contains(card.name())) throw invalid("Защиту можно сыграть только как ответ на действие");
            validateInfectionDiscard(state, playerId, card);
            state.addToDiscard(state.removeCard(playerId, cardId));
            state.setRemainingActions(Math.max(0, state.getRemainingActions() - 1));
            consumeAction(state, playerId);
        }
        publish(state);
    }

    public void playCard(String roomCode, String playerId, int cardId,
                         String targetPlayerId, Integer offeredCardId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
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
            PendingCardSelection selection = state.getPendingCardSelection();
            if (selection == null || !selection.playerId().equals(playerId)
                    || !selection.cardIds().contains(cardId)) throw invalid("Нет ожидающего выбора карты");
            for (int drawnId : selection.cardIds()) {
                if (drawnId != cardId) state.addToDiscard(state.removeCard(playerId, drawnId));
            }
            state.setPendingCardSelection(null);
            state.setRemainingActions(1);
            state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);
        }
        publish(state);
    }

    /** Starts the mandatory blind exchange with the next eligible player. */
    public void beginExchange(String roomCode, String playerId, int offeredCardId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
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
            PendingDefense pending = requirePending(state, playerId, true);
            Card received = findCard(state.getHand(playerId), cardId);
            if (received == null) throw invalid("Выбранная карта не принадлежит игроку");
            applyExchange(state, pending.actorId(), pending.targetId(), pending.offeredCardId(), cardId,
                    pending.actionCard() == CardName.SEDUCTION);
            clearPending(state);
            finishTurn(state, pending.actorId());
        }
        publish(state);
    }

    /** Compatibility entry point for older clients and existing unit tests. */
    public void exchangeCards(String roomCode, String playerId, int cardId,
                              String targetPlayerId, int targetCardId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            validateTurnAndPhase(state, playerId, TurnPhase.END_TURN_EXCHANGE);
            if (targetPlayerId == null || targetPlayerId.equals(playerId)
                    || !state.getSeatingOrder().contains(targetPlayerId) || !state.isAlive(targetPlayerId)) {
                throw invalid("Для обмена выберите другого активного игрока");
            }
            applyExchange(state, playerId, targetPlayerId, cardId, targetCardId, false);
            finishTurn(state, playerId);
        }
        publish(state);
    }

    public void defend(String roomCode, String playerId, int defenseCardId) {
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            PendingDefense pending = requirePending(state, playerId, false);
            Card defense = findCard(state.getHand(playerId), defenseCardId);
            if (defense == null || !DEFENSE_CARDS.contains(defense.name())) throw invalid("Карта защиты не принадлежит игроку");
            if (!isValidDefense(defense.name(), pending)) throw invalid("Эта карта защиты недоступна для текущего действия");
            if (state.isQuarantined(playerId)) throw invalid("Игрок на карантине не может разыграть защиту");
            state.removeCard(playerId, defenseCardId);
            state.addToDiscard(defense);
            drawReplacementEvent(state, playerId);

            switch (defense.name()) {
                case NO_BARBECUE -> {
                    clearPending(state);
                    consumeAction(state, pending.actorId());
                }
                case IM_FINE_HERE -> {
                    clearPending(state);
                    consumeAction(state, pending.actorId());
                }
                case FEAR, NO_THANKS -> {
                    if (defense.name() == CardName.FEAR && pending.offeredCardId() != null) {
                        Card shown = findCard(state.getHand(pending.actorId()), pending.offeredCardId());
                        notifyPrivate(state, playerId, pending.actorId(), playerId, "Отклонённая карта", shown == null ? List.of() : List.of(shown));
                    }
                    clearPending(state);
                    finishTurn(state, pending.actorId());
                }
                case MISSED -> passExchange(state, pending);
                default -> throw invalid("Неизвестная защита");
            }
        }
        publish(state);
    }

    private void passExchange(ActiveGameState state, PendingDefense pending) {
        String nextId = nextPlayerId(state, pending.targetId());
        clearPending(state);
        if (nextId == null || state.isQuarantined(nextId) || hasDoorAlongPath(state, pending.actorId(), nextId)) {
            finishTurn(state, pending.actorId());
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
        ActiveGameState state = getState(roomCode);
        synchronized (state) {
            PendingDefense pending = state.getPendingDefense();
            if (pending == null || !pending.id().equals(pendingId)) return;
            clearPending(state);
            if (pending.exchange()) {
                List<Card> hand = state.getHand(pending.targetId());
                if (!hand.isEmpty()) {
                    Card chosen = hand.get(new Random().nextInt(hand.size()));
                    try {
                        applyExchange(state, pending.actorId(), pending.targetId(), pending.offeredCardId(), chosen.id(),
                                pending.actionCard() == CardName.SEDUCTION);
                    } catch (InvalidGameActionException ignored) {
                        // Invalidated by a concurrent state change; the timed-out offer ends without a trade.
                    }
                }
                finishTurn(state, pending.actorId());
            } else if (pending.actionCard() == CardName.FLAMETHROWER) {
                eliminatePlayer(state, pending.targetId());
                consumeAction(state, pending.actorId());
            } else if (pending.actionCard() == CardName.RUN_AWAY) {
                state.swapSeats(pending.actorId(), pending.targetId());
                consumeAction(state, pending.actorId());
            } else if (pending.actionCard() == CardName.CHANGE_PLACES) {
                state.swapSeats(pending.actorId(), pending.targetId());
                consumeAction(state, pending.actorId());
            }
        }
        publish(state);
    }

    private void eliminatePlayer(ActiveGameState state, String playerId) {
        for (Card card : new ArrayList<>(state.getHand(playerId))) {
            state.addToDiscard(state.removeCard(playerId, card.id()));
        }
        Card quarantine = state.removeQuarantine(playerId);
        if (quarantine != null) state.addToDiscard(quarantine);
        state.setAlive(playerId, false);
        notifyRoom(state, null, playerId, "Игрок выбыл из игры", List.of());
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
        return gameStartService.getActiveGame(roomCode == null ? "" : roomCode.trim().toUpperCase(Locale.ROOT))
                .orElseThrow(() -> invalid("Активная игра не найдена"));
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
