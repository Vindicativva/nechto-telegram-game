package ru.nechto.dto.game;

import ru.nechto.entity.RoomParticipantEntity;
import ru.nechto.model.Card;
import ru.nechto.model.ConnectionStatus;
import ru.nechto.model.EliminationReason;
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
    private volatile PendingPanic pendingPanic;
    private volatile GameOverResult gameOverResult;
    private volatile int remainingActions = 1;
    private final Map<Integer, Card> lockedDoors = new HashMap<>();
    private final Map<String, Card> quarantineCards = new ConcurrentHashMap<>();
    private final Set<String> quarantineAppliedThisTurn = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> quarantineRounds;
    private final Map<String, Boolean> aliveStatus;
    private final Map<String, EliminationReason> eliminationReasons = new ConcurrentHashMap<>();
    private final Map<String, ConnectionStatus> connectionStatuses = new ConcurrentHashMap<>();
    private final Map<String, Instant> disconnectedAtMap = new ConcurrentHashMap<>();
    private final Map<String, String> usernames = new ConcurrentHashMap<>();
    private final Map<String, String> displayNames = new ConcurrentHashMap<>();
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
        for (String pid : seatingOrder) {
            connectionStatuses.putIfAbsent(pid, ConnectionStatus.ONLINE);
        }
    }

    /**
     * Инициализирует метаданные участников (имена и статусы подключения) из сущностей комнаты.
     */
    public void initParticipantMetadata(List<RoomParticipantEntity> participants) {
        if (participants == null) return;
        for (RoomParticipantEntity p : participants) {
            if (p.getTelegramId() == null) continue;
            if (p.getUsername() != null) {
                usernames.put(p.getTelegramId(), p.getUsername());
            }
            if (p.getDisplayName() != null) {
                displayNames.put(p.getTelegramId(), p.getDisplayName());
            }
            if (p.getConnectionStatus() != null) {
                connectionStatuses.put(p.getTelegramId(), p.getConnectionStatus());
            }
            if (p.getDisconnectedAt() != null) {
                disconnectedAtMap.put(p.getTelegramId(), p.getDisconnectedAt());
            } else {
                disconnectedAtMap.remove(p.getTelegramId());
            }
        }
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

    public PendingPanic getPendingPanic() {
        return pendingPanic;
    }

    public void setPendingPanic(PendingPanic pendingPanic) {
        this.pendingPanic = pendingPanic;
    }

    public GameOverResult getGameOverResult() {
        return gameOverResult;
    }

    public void setGameOverResult(GameOverResult gameOverResult) {
        this.gameOverResult = gameOverResult;
    }

    public int getRemainingActions() { return remainingActions; }

    public void setRemainingActions(int remainingActions) { this.remainingActions = remainingActions; }

    public void setRole(String telegramId, PlayerRole role) { roles.put(telegramId, role); }

    public EliminationReason getEliminationReason(String telegramId) {
        return eliminationReasons.get(telegramId);
    }

    public void setEliminationReason(String telegramId, EliminationReason reason) {
        if (telegramId != null && reason != null) {
            eliminationReasons.put(telegramId, reason);
        }
    }

    public void markDisconnected(String telegramId, Instant at) {
        if (telegramId == null) return;
        connectionStatuses.put(telegramId, ConnectionStatus.DISCONNECTED);
        disconnectedAtMap.put(telegramId, at != null ? at : Instant.now());
    }

    public void markReconnected(String telegramId) {
        if (telegramId == null) return;
        connectionStatuses.put(telegramId, ConnectionStatus.ONLINE);
        disconnectedAtMap.remove(telegramId);
    }

    public ConnectionStatus getConnectionStatus(String telegramId) {
        return connectionStatuses.getOrDefault(telegramId, ConnectionStatus.ONLINE);
    }

    public Instant getDisconnectedAt(String telegramId) {
        return disconnectedAtMap.get(telegramId);
    }

    public String getDisplayName(String telegramId) {
        return displayNames.getOrDefault(telegramId, telegramId);
    }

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

    public synchronized void addToDiscard(Card card) {
        if (card != null) {
            discardPile.add(card);
        }
    }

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

    public synchronized long countLivingPlayers() {
        return seatingOrder.stream().filter(this::isAlive).count();
    }

    /**
     * Возвращает список живых игроков в текущем направлении хода, начиная со {@code startPlayerId}.
     */
    public synchronized List<String> getLivingPlayersInDirection(String startPlayerId) {
        if (seatingOrder.isEmpty()) return List.of();
        int startPos = seatingOrder.indexOf(startPlayerId);
        if (startPos < 0) startPos = Math.floorMod(currentTurnIndex, seatingOrder.size());
        int step = turnDirection == TurnDirection.COUNTER_CLOCKWISE ? -1 : 1;
        List<String> result = new ArrayList<>();
        for (int offset = 0; offset < seatingOrder.size(); offset++) {
            int idx = Math.floorMod(startPos + step * offset, seatingOrder.size());
            String pid = seatingOrder.get(idx);
            if (isAlive(pid)) {
                result.add(pid);
            }
        }
        return result;
    }

    /**
     * Возвращает живого игрока на расстоянии {@code steps} живых игроков в направлении {@code stepDirection} (+1 или -1).
     */
    public synchronized String getLivingNeighborInDirection(String playerId, int stepDirection, int steps) {
        if (steps <= 0 || countLivingPlayers() < 2) return null;
        int start = seatingOrder.indexOf(playerId);
        if (start < 0) return null;
        int count = 0;
        int pos = start;
        int guard = 0;
        int maxIterations = seatingOrder.size() * (steps + 1);
        while (guard++ < maxIterations) {
            pos = Math.floorMod(pos + stepDirection, seatingOrder.size());
            String candidate = seatingOrder.get(pos);
            if (isAlive(candidate)) {
                count++;
                if (count == steps) {
                    return candidate;
                }
            }
        }
        return null;
    }

    public synchronized boolean areNeighbors(String firstId, String secondId) {
        if (firstId == null || secondId == null || firstId.equals(secondId)) return false;
        if (!seatingOrder.contains(firstId) || !seatingOrder.contains(secondId)) return false;
        if (!isAlive(firstId) || !isAlive(secondId)) return false;
        return secondId.equals(getLivingNeighborInDirection(firstId, 1, 1))
                || secondId.equals(getLivingNeighborInDirection(firstId, -1, 1));
    }

    /**
     * Возвращает список индексов рёбер между живыми соседями (дуга без живых игроков между ними).
     */
    private List<Integer> findNeighborArcEdges(String firstId, String secondId) {
        int first = seatingOrder.indexOf(firstId);
        int second = seatingOrder.indexOf(secondId);
        int size = seatingOrder.size();
        if (first < 0 || second < 0 || first == second || size < 2) return List.of();

        int dirStep = turnDirection == TurnDirection.COUNTER_CLOCKWISE ? -1 : 1;
        List<Integer> forwardArc = collectEmptyLivingArc(first, second, dirStep, size);
        if (forwardArc != null) {
            return forwardArc;
        }
        List<Integer> backwardArc = collectEmptyLivingArc(first, second, -dirStep, size);
        return backwardArc != null ? backwardArc : List.of();
    }

    private List<Integer> collectEmptyLivingArc(int fromIdx, int toIdx, int step, int size) {
        List<Integer> edges = new ArrayList<>();
        int pos = fromIdx;
        for (int i = 0; i < size; i++) {
            int next = Math.floorMod(pos + step, size);
            int edge = step > 0 ? pos : next;
            edges.add(edge);
            if (next == toIdx) {
                return edges;
            }
            if (isAlive(seatingOrder.get(next))) {
                return null; // Между ними сидит другой живой игрок
            }
            pos = next;
        }
        return null;
    }

    public synchronized boolean hasDoorBetween(String firstId, String secondId) {
        int first = seatingOrder.indexOf(firstId), second = seatingOrder.indexOf(secondId);
        int size = seatingOrder.size();
        if (first < 0 || second < 0 || first == second || size < 2) return false;
        if (Math.floorMod(first + 1, size) == second) {
            return lockedDoors.containsKey(first);
        }
        if (Math.floorMod(second + 1, size) == first) {
            return lockedDoors.containsKey(second);
        }
        if (!areNeighbors(firstId, secondId)) return false;
        List<Integer> arc = findNeighborArcEdges(firstId, secondId);
        return arc.stream().anyMatch(lockedDoors::containsKey);
    }

    public synchronized boolean hasAnyDoorBetween(String firstId, String secondId) {
        return hasDoorBetween(firstId, secondId);
    }

    public synchronized boolean addDoorBetween(String firstId, String secondId, Card door) {
        if (!areNeighbors(firstId, secondId)) return false;
        if (hasDoorBetween(firstId, secondId)) return false;
        List<Integer> arc = findNeighborArcEdges(firstId, secondId);
        if (arc.isEmpty()) return false;
        lockedDoors.put(arc.get(0), door);
        return true;
    }

    public synchronized Card removeDoorBetween(String firstId, String secondId) {
        int first = seatingOrder.indexOf(firstId), second = seatingOrder.indexOf(secondId);
        int size = seatingOrder.size();
        if (first < 0 || second < 0 || first == second || size < 2) return null;
        if (Math.floorMod(first + 1, size) == second && lockedDoors.containsKey(first)) {
            return lockedDoors.remove(first);
        }
        if (Math.floorMod(second + 1, size) == first && lockedDoors.containsKey(second)) {
            return lockedDoors.remove(second);
        }
        if (!areNeighbors(firstId, secondId)) return null;
        for (int edge : findNeighborArcEdges(firstId, secondId)) {
            if (lockedDoors.containsKey(edge)) {
                return lockedDoors.remove(edge);
            }
        }
        return null;
    }

    /**
     * Удаляет дублирующую дверь, если после выбытия игрока между двумя выжившими соседями оказалось две двери.
     */
    public synchronized Card cleanupDuplicateDoorsAfterElimination(String eliminatedId) {
        int deadPos = seatingOrder.indexOf(eliminatedId);
        if (deadPos < 0 || countLivingPlayers() < 2) return null;
        String leftLiving = getLivingNeighborInDirection(eliminatedId, -1, 1);
        String rightLiving = getLivingNeighborInDirection(eliminatedId, 1, 1);
        if (leftLiving == null || rightLiving == null || leftLiving.equals(rightLiving)) return null;
        List<Integer> arc = collectEmptyLivingArc(seatingOrder.indexOf(leftLiving), seatingOrder.indexOf(rightLiving), 1, seatingOrder.size());
        if (arc == null) return null;
        int doorCount = 0;
        Integer duplicateEdge = null;
        for (int edge : arc) {
            if (lockedDoors.containsKey(edge)) {
                doorCount++;
                if (doorCount > 1) {
                    duplicateEdge = edge;
                    break;
                }
            }
        }
        return duplicateEdge != null ? lockedDoors.remove(duplicateEdge) : null;
    }

    public synchronized List<Card> removeAllDoors() {
        List<Card> removed = new ArrayList<>(lockedDoors.values());
        lockedDoors.clear();
        return removed;
    }

    public synchronized List<Card> removeAllQuarantines() {
        List<Card> removed = new ArrayList<>(quarantineCards.values());
        quarantineCards.clear();
        quarantineAppliedThisTurn.clear();
        for (String pid : quarantineRounds.keySet()) {
            quarantineRounds.put(pid, 0);
        }
        return removed;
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
            String username = entity != null ? entity.getUsername() : usernames.get(telegramId);
            String displayName = entity != null ? entity.getDisplayName() : displayNames.getOrDefault(telegramId, telegramId);
            ConnectionStatus connStatus = entity != null && entity.getConnectionStatus() != null
                    ? entity.getConnectionStatus()
                    : getConnectionStatus(telegramId);
            Instant disconnectedAt = entity != null && entity.getDisconnectedAt() != null
                    ? entity.getDisconnectedAt()
                    : getDisconnectedAt(telegramId);
            int cardsCount = getHand(telegramId).size();
            boolean alive = isAlive(telegramId);
            int quarantine = getQuarantineRounds(telegramId);
            EliminationReason reason = getEliminationReason(telegramId);

            playerInfos.add(new PublicPlayerInfo(
                    telegramId,
                    username,
                    displayName,
                    i,
                    cardsCount,
                    alive,
                    quarantine,
                    connStatus,
                    disconnectedAt,
                    reason
            ));
        }

        PendingPanic panic = pendingPanic;
        GameOverResult gameOver = gameOverResult;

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
                        ? pendingDefense.actionCard().name() : "EXCHANGE" : null,
                panic != null ? panic.panicCard().name() : null,
                panic != null ? panic.pendingResponderIds() : null,
                gameOver != null ? gameOver.winnerTeam() : null,
                gameOver != null ? gameOver.victoryCondition() : null
        );
    }

    public PlayerPrivateState toPlayerPrivateState(String telegramId) {
        PlayerRole role = roles.get(telegramId);
        List<Card> cards = getHand(telegramId);
        int pos = getPosition(telegramId);
        if (status == RoomStatus.FINISHED || turnPhase == TurnPhase.GAME_OVER || !isAlive(telegramId)) {
            return new PlayerPrivateState(
                    roomCode,
                    telegramId,
                    role,
                    cards,
                    pos,
                    false,
                    List.of(),
                    null
            );
        }

        boolean isMyTurn = telegramId != null && telegramId.equals(getCurrentTurnPlayerId());
        List<String> actions;
        PlayerPrivateState.PanicChoice panicChoice = null;
        PendingPanic panic = pendingPanic;
        if (panic != null && telegramId != null) {
            boolean isResponder = panic.panicCard() == ru.nechto.model.CardName.CONFESSION_TIME
                    ? telegramId.equals(panic.currentResponderId())
                    : panic.pendingResponderIds().contains(telegramId);
            actions = isResponder ? List.of("RESOLVE_PANIC") : List.of();
            if (isResponder) {
                panicChoice = new PlayerPrivateState.PanicChoice(
                        panic.id(), panic.panicCard(), panic.validTargetIds(), panic.requiredCardsCount(), panic.expiresAtMillis());
            }
        } else if (pendingDefense != null && telegramId != null && telegramId.equals(pendingDefense.targetId())) {
            actions = pendingDefense.exchange()
                    ? List.of("DEFEND", "ACCEPT_EXCHANGE")
                    : List.of("DEFEND", "ACCEPT_ACTION");
        } else if (pendingCardSelection != null && telegramId != null
                && telegramId.equals(pendingCardSelection.playerId())) {
            actions = List.of("SELECT_PERSEVERANCE_CARD");
        } else {
            actions = isMyTurn
                    ? turnPhase == TurnPhase.PLAY_OR_DISCARD && isQuarantined(telegramId)
                        ? List.of("DISCARD_CARD") : List.of(turnPhase.name())
                    : List.of();
        }
        if (role == PlayerRole.THE_THING) {
            actions = new ArrayList<>(actions);
            actions.add("DECLARE_NO_HUMANS");
        }

        return new PlayerPrivateState(
                roomCode,
                telegramId,
                role,
                cards,
                pos,
                isMyTurn,
                actions,
                panicChoice
        );
    }
}
