package ru.nechto.dto.game;

import ru.nechto.entity.RoomParticipantEntity;
import ru.nechto.model.Card;
import ru.nechto.model.ConnectionStatus;
import ru.nechto.model.PlayerRole;
import ru.nechto.model.RoomStatus;
import ru.nechto.model.TurnDirection;
import ru.nechto.model.TurnPhase;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Серверное активное состояние начатой партии в оперативной памяти приложения.
 * Хранит полный защищенный контекст игры.
 */
public class ActiveGameState {

    private final String roomCode;
    private volatile RoomStatus status;
    private final List<String> seatingOrder; // telegramIds in mutable seat order (0..N-1)
    private final Map<String, PlayerRole> roles;
    private final Map<String, List<Card>> hands;
    private final List<Card> drawPile;
    private final List<Card> discardPile;
    private volatile int currentTurnIndex;
    private volatile TurnDirection turnDirection;
    private volatile TurnPhase turnPhase = TurnPhase.DRAW_CARD;
    private volatile PendingDefense pendingDefense;
    private volatile PendingCardSelection pendingCardSelection;
    private volatile int remainingActions = 1;
    private final Map<Integer, Card> lockedDoors = new HashMap<>();
    private final Map<String, Card> quarantineCards = new ConcurrentHashMap<>();
    private final Set<String> quarantineAppliedThisTurn = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> quarantineRounds;
    private final Map<String, Boolean> aliveStatus;
    private final Instant startedAt;

    public ActiveGameState(String roomCode,
                           RoomStatus status,
                           List<String> seatingOrder,
                           Map<String, PlayerRole> roles,
                           Map<String, List<Card>> hands,
                           List<Card> drawPile,
                           List<Card> discardPile,
                           int currentTurnIndex,
                           TurnDirection turnDirection,
                           Map<String, Integer> quarantineRounds,
                           Map<String, Boolean> aliveStatus,
                           Instant startedAt) {
        this.roomCode = roomCode;
        this.status = status;
        this.seatingOrder = new ArrayList<>(seatingOrder);
        this.roles = new ConcurrentHashMap<>(roles);
        Map<String, List<Card>> handMap = new ConcurrentHashMap<>();
        for (Map.Entry<String, List<Card>> entry : hands.entrySet()) {
            handMap.put(entry.getKey(), Collections.synchronizedList(new ArrayList<>(entry.getValue())));
        }
        this.hands = handMap;
        this.drawPile = Collections.synchronizedList(new ArrayList<>(drawPile));
        this.discardPile = Collections.synchronizedList(new ArrayList<>(discardPile));
        this.currentTurnIndex = currentTurnIndex;
        this.turnDirection = turnDirection;
        this.quarantineRounds = new ConcurrentHashMap<>(quarantineRounds);
        this.aliveStatus = new ConcurrentHashMap<>(aliveStatus);
        this.startedAt = startedAt;
    }

    public String getRoomCode() {
        return roomCode;
    }

    public RoomStatus getStatus() {
        return status;
    }

    public void setStatus(RoomStatus status) {
        this.status = status;
    }

    public List<String> getSeatingOrder() {
        synchronized (this) { return Collections.unmodifiableList(new ArrayList<>(seatingOrder)); }
    }

    public PlayerRole getRole(String telegramId) {
        return roles.get(telegramId);
    }

    public Map<String, PlayerRole> getRoles() {
        return Collections.unmodifiableMap(roles);
    }

    public List<Card> getHand(String telegramId) {
        List<Card> hand = hands.get(telegramId);
        return hand != null ? Collections.unmodifiableList(hand) : Collections.emptyList();
    }

    public Map<String, List<Card>> getHands() {
        return Collections.unmodifiableMap(hands);
    }

    public List<Card> getDrawPile() {
        return Collections.unmodifiableList(drawPile);
    }

    public List<Card> getDiscardPile() {
        return Collections.unmodifiableList(discardPile);
    }

    public int getCurrentTurnIndex() {
        return currentTurnIndex;
    }

    public void setCurrentTurnIndex(int currentTurnIndex) {
        this.currentTurnIndex = currentTurnIndex;
    }

    public String getCurrentTurnPlayerId() {
        if (seatingOrder.isEmpty()) return null;
        int idx = Math.floorMod(currentTurnIndex, seatingOrder.size());
        return seatingOrder.get(idx);
    }

    public TurnDirection getTurnDirection() {
        return turnDirection;
    }

    public TurnPhase getTurnPhase() { return turnPhase; }

    public void setTurnPhase(TurnPhase turnPhase) { this.turnPhase = turnPhase; }

    public PendingDefense getPendingDefense() { return pendingDefense; }

    public void setPendingDefense(PendingDefense pendingDefense) { this.pendingDefense = pendingDefense; }

    public PendingCardSelection getPendingCardSelection() { return pendingCardSelection; }

    public void setPendingCardSelection(PendingCardSelection pendingCardSelection) {
        this.pendingCardSelection = pendingCardSelection;
    }

    public int getRemainingActions() { return remainingActions; }

    public void setRemainingActions(int remainingActions) { this.remainingActions = remainingActions; }

    public void setRole(String telegramId, PlayerRole role) { roles.put(telegramId, role); }

    public synchronized Card drawTopCard(Random random) {
        if (drawPile.isEmpty() && !discardPile.isEmpty()) {
            List<Card> reshuffled = new ArrayList<>(discardPile);
            Collections.shuffle(reshuffled, random);
            discardPile.clear();
            drawPile.addAll(reshuffled);
        }
        return drawPile.isEmpty() ? null : drawPile.remove(0);
    }

    public synchronized Card removeCard(String telegramId, int cardId) {
        List<Card> hand = hands.get(telegramId);
        if (hand == null) return null;
        for (int i = 0; i < hand.size(); i++) {
            if (hand.get(i).id() == cardId) return hand.remove(i);
        }
        return null;
    }

    public synchronized void addCard(String telegramId, Card card) {
        List<Card> hand = hands.get(telegramId);
        if (hand != null) hand.add(card);
    }

    public synchronized void addToDiscard(Card card) { discardPile.add(card); }

    public synchronized void addToDrawPile(List<Card> cards) { drawPile.addAll(cards); }

    public int nextActiveTurnIndex() {
        if (seatingOrder.isEmpty()) return currentTurnIndex;
        int step = turnDirection == TurnDirection.COUNTER_CLOCKWISE ? -1 : 1;
        for (int offset = 1; offset <= seatingOrder.size(); offset++) {
            int candidate = Math.floorMod(currentTurnIndex + step * offset, seatingOrder.size());
            if (isAlive(seatingOrder.get(candidate))) return candidate;
        }
        return currentTurnIndex;
    }

    public void setTurnDirection(TurnDirection turnDirection) {
        this.turnDirection = turnDirection;
    }

    public int getPosition(String telegramId) {
        synchronized (this) { return seatingOrder.indexOf(telegramId); }
    }

    public synchronized boolean areNeighbors(String firstId, String secondId) {
        int first = seatingOrder.indexOf(firstId), second = seatingOrder.indexOf(secondId);
        int count = seatingOrder.size();
        return first >= 0 && second >= 0 && first != second && count > 1
                && (Math.floorMod(first + 1, count) == second || Math.floorMod(second + 1, count) == first);
    }

    public synchronized boolean hasDoorBetween(String firstId, String secondId) {
        if (!areNeighbors(firstId, secondId)) return false;
        int first = seatingOrder.indexOf(firstId), second = seatingOrder.indexOf(secondId);
        int edge = Math.floorMod(first + 1, seatingOrder.size()) == second ? first : second;
        return lockedDoors.containsKey(edge);
    }

    public synchronized boolean hasAnyDoorBetween(String firstId, String secondId) {
        return hasDoorBetween(firstId, secondId);
    }

    public synchronized boolean addDoorBetween(String firstId, String secondId, Card door) {
        if (!areNeighbors(firstId, secondId)) return false;
        int first = seatingOrder.indexOf(firstId), second = seatingOrder.indexOf(secondId);
        int edge = Math.floorMod(first + 1, seatingOrder.size()) == second ? first : second;
        if (lockedDoors.containsKey(edge)) return false;
        lockedDoors.put(edge, door);
        return true;
    }

    public synchronized Card removeDoorBetween(String firstId, String secondId) {
        if (!areNeighbors(firstId, secondId)) return null;
        int first = seatingOrder.indexOf(firstId), second = seatingOrder.indexOf(secondId);
        int edge = Math.floorMod(first + 1, seatingOrder.size()) == second ? first : second;
        return lockedDoors.remove(edge);
    }

    public synchronized Set<Integer> getLockedDoorEdges() { return Set.copyOf(lockedDoors.keySet()); }

    public synchronized boolean swapSeats(String firstId, String secondId) {
        int first = seatingOrder.indexOf(firstId), second = seatingOrder.indexOf(secondId);
        if (first < 0 || second < 0 || first == second) return false;
        Collections.swap(seatingOrder, first, second);
        return true;
    }

    public synchronized void markQuarantined(String telegramId, int rounds, boolean startsThisTurn, Card card) {
        quarantineRounds.put(telegramId, rounds);
        quarantineCards.put(telegramId, card);
        if (startsThisTurn) quarantineAppliedThisTurn.add(telegramId);
    }

    public synchronized Card removeQuarantine(String telegramId) {
        quarantineRounds.put(telegramId, 0);
        quarantineAppliedThisTurn.remove(telegramId);
        return quarantineCards.remove(telegramId);
    }

    public boolean isQuarantined(String telegramId) { return getQuarantineRounds(telegramId) > 0; }

    public synchronized Card finishPersonalTurn(String telegramId) {
        if (quarantineAppliedThisTurn.remove(telegramId)) return null;
        int rounds = quarantineRounds.getOrDefault(telegramId, 0);
        if (rounds <= 0) return null;
        if (rounds == 1) {
            quarantineRounds.put(telegramId, 0);
            return quarantineCards.remove(telegramId);
        }
        quarantineRounds.put(telegramId, rounds - 1);
        return null;
    }

    public synchronized int findNextActiveIndexAfter(String playerId) {
        int position = seatingOrder.indexOf(playerId);
        if (position < 0 || seatingOrder.isEmpty()) return currentTurnIndex;
        int step = turnDirection == TurnDirection.COUNTER_CLOCKWISE ? -1 : 1;
        for (int offset = 1; offset <= seatingOrder.size(); offset++) {
            int candidate = Math.floorMod(position + step * offset, seatingOrder.size());
            if (isAlive(seatingOrder.get(candidate))) return candidate;
        }
        return position;
    }

    public synchronized int findNextPlayerIndexAfter(String playerId) {
        int position = seatingOrder.indexOf(playerId);
        if (position < 0 || seatingOrder.isEmpty()) return -1;
        int step = turnDirection == TurnDirection.COUNTER_CLOCKWISE ? -1 : 1;
        for (int offset = 1; offset < seatingOrder.size(); offset++) {
            int candidate = Math.floorMod(position + step * offset, seatingOrder.size());
            String candidateId = seatingOrder.get(candidate);
            if (isAlive(candidateId)) return candidate;
        }
        return -1;
    }

    public boolean isAlive(String telegramId) {
        return aliveStatus.getOrDefault(telegramId, true);
    }

    public void setAlive(String telegramId, boolean alive) {
        aliveStatus.put(telegramId, alive);
    }

    public int getQuarantineRounds(String telegramId) {
        return quarantineRounds.getOrDefault(telegramId, 0);
    }

    public void setQuarantineRounds(String telegramId, int rounds) {
        quarantineRounds.put(telegramId, rounds);
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public PublicGameState toPublicGameState(List<RoomParticipantEntity> participants) {
        Map<String, RoomParticipantEntity> pMap = new HashMap<>();
        if (participants != null) {
            for (RoomParticipantEntity p : participants) {
                pMap.put(p.getTelegramId(), p);
            }
        }

        List<PublicPlayerInfo> playerInfos = new ArrayList<>(seatingOrder.size());
        for (int i = 0; i < seatingOrder.size(); i++) {
            String telegramId = seatingOrder.get(i);
            RoomParticipantEntity entity = pMap.get(telegramId);
            String username = entity != null ? entity.getUsername() : null;
            String displayName = entity != null ? entity.getDisplayName() : telegramId;
            ConnectionStatus connStatus = entity != null ? entity.getConnectionStatus() : ConnectionStatus.ONLINE;
            int cardsCount = getHand(telegramId).size();
            boolean alive = isAlive(telegramId);
            int quarantine = getQuarantineRounds(telegramId);

            playerInfos.add(new PublicPlayerInfo(
                    telegramId,
                    username,
                    displayName,
                    i,
                    cardsCount,
                    alive,
                    quarantine,
                    connStatus
            ));
        }

        return new PublicGameState(
                roomCode,
                status,
                currentTurnIndex,
                getCurrentTurnPlayerId(),
                turnDirection,
                turnPhase,
                drawPile.size(),
                discardPile.size(),
                Collections.unmodifiableList(playerInfos),
                getLockedDoorEdges(),
                pendingDefense != null ? pendingDefense.targetId() : null,
                pendingDefense != null ? pendingDefense.actionCard() != null
                        ? pendingDefense.actionCard().name() : "EXCHANGE" : null
        );
    }

    public PlayerPrivateState toPlayerPrivateState(String telegramId) {
        PlayerRole role = roles.get(telegramId);
        List<Card> cards = getHand(telegramId);
        int pos = getPosition(telegramId);
        boolean isMyTurn = telegramId != null && telegramId.equals(getCurrentTurnPlayerId());
        List<String> actions;
        if (pendingDefense != null && telegramId != null && telegramId.equals(pendingDefense.targetId())) {
            actions = List.of("DEFEND", "ACCEPT_EXCHANGE");
        } else if (pendingCardSelection != null && telegramId != null
                && telegramId.equals(pendingCardSelection.playerId())) {
            actions = List.of("SELECT_PERSEVERANCE_CARD");
        } else {
            actions = isMyTurn
                    ? turnPhase == TurnPhase.PLAY_OR_DISCARD && isQuarantined(telegramId)
                        ? List.of("DISCARD_CARD") : List.of(turnPhase.name())
                    : List.of();
        }

        return new PlayerPrivateState(
                roomCode,
                telegramId,
                role,
                cards,
                pos,
                isMyTurn,
                actions
        );
    }
}
