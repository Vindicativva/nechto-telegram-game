package ru.nechto.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import ru.nechto.dto.game.ActiveGameState;
import ru.nechto.dto.game.GameActionEvent;
import ru.nechto.dto.game.PendingDefense;
import ru.nechto.exception.InvalidGameActionException;
import ru.nechto.model.Card;
import ru.nechto.model.CardName;
import ru.nechto.model.CardType;
import ru.nechto.model.PlayerRole;
import ru.nechto.model.RoomStatus;
import ru.nechto.model.TurnDirection;
import ru.nechto.model.TurnPhase;
import ru.nechto.websocket.RoomWebSocketBroadcaster;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GameCardEffectsTest {
    private GameStartService starts;
    private GameTurnService turns;
    private RoomWebSocketBroadcaster broadcaster;
    private ActiveGameState state;

    @BeforeEach
    void setUp() {
        starts = mock(GameStartService.class);
        broadcaster = mock(RoomWebSocketBroadcaster.class);
        turns = new GameTurnService(starts, broadcaster);
        ReflectionTestUtils.setField(turns, "defenseTimeoutMillis", 60_000L);
    }

    @AfterEach
    void tearDown() { turns.stopTimeouts(); }

    @Test
    void analysisAndSuspicionSendPrivateCardResults() {
        Card secret = card(20, CardName.AXE);
        state = state(Map.of("p0", List.of(card(21, CardName.ANALYSIS), card(22, CardName.SUSPICION)),
                "p1", List.of(secret), "p2", List.of(card(23, CardName.WHISKEY)), "p3", List.of()));
        turns.playCard("ROOM", "p0", 21, "p1", null);
        verify(broadcaster).sendPrivateState(eq("p0"), any(GameActionEvent.class));
        assertThat(state.getHand("p1")).containsExactly(secret);
        state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);
        state.setRemainingActions(1);
        turns.playCard("ROOM", "p0", 22, "p1", null);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    @Test
    void whiskeyRevealsOnlyWhenPlayedOnSelf() {
        state = state(Map.of("p0", List.of(card(21, CardName.WHISKEY), card(22, CardName.AXE)),
                "p1", List.of(), "p2", List.of(), "p3", List.of()));
        turns.playCard("ROOM", "p0", 21, "p0", null);
        verify(broadcaster).broadcastToRoom(eq("ROOM"), any(GameActionEvent.class));
        assertThat(state.getHand("p0")).containsExactly(card(22, CardName.AXE));
    }

    @Test
    void quarantineBlocksActionsAndExpiresAfterThreePersonalTurns() {
        Card quarantine = card(21, CardName.QUARANTINE);
        state = state(Map.of("p0", List.of(quarantine), "p1", List.of(), "p2", List.of(), "p3", List.of()));
        turns.playCard("ROOM", "p0", 21, "p0", null);
        assertThat(state.getQuarantineRounds("p0")).isEqualTo(3);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
        assertThat(state.finishPersonalTurn("p0")).isNull(); // The current turn does not count.
        assertThat(state.getQuarantineRounds("p0")).isEqualTo(3);
        assertThat(state.finishPersonalTurn("p0")).isNull();
        assertThat(state.getQuarantineRounds("p0")).isEqualTo(2);
        assertThat(state.finishPersonalTurn("p0")).isNull();
        Card expired = state.finishPersonalTurn("p0");
        assertThat(expired).isEqualTo(quarantine);
        assertThat(state.getQuarantineRounds("p0")).isZero();
    }

    @Test
    void axeRemovesDoorOrQuarantineCard() {
        Card door = card(24, CardName.LOCKED_DOOR);
        Card quarantine = card(25, CardName.QUARANTINE);
        state = state(Map.of("p0", List.of(card(21, CardName.AXE), card(22, CardName.AXE)),
                "p1", List.of(), "p2", List.of(), "p3", List.of()));
        state.addDoorBetween("p0", "p1", door);
        state.markQuarantined("p1", 2, false, quarantine);
        turns.playCard("ROOM", "p0", 21, "p1", null);
        assertThat(state.hasDoorBetween("p0", "p1")).isFalse();
        assertThat(state.isQuarantined("p1")).isTrue();
        assertThat(state.getDiscardPile()).contains(door);
        state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);
        state.setRemainingActions(1);
        turns.playCard("ROOM", "p0", 22, "p1", null);
        assertThat(state.isQuarantined("p1")).isFalse();
        assertThat(state.getDiscardPile()).contains(quarantine);
    }

    @Test
    void doorStaysAtTheSameSeatEdgeWhenPlayersMove() {
        state = state(Map.of("p0", List.of(card(21, CardName.LOCKED_DOOR)),
                "p1", List.of(), "p2", List.of(), "p3", List.of()));
        turns.playCard("ROOM", "p0", 21, "p1", null);
        assertThat(state.getLockedDoorEdges()).contains(0);
        state.swapSeats("p0", "p2");
        assertThat(state.hasDoorBetween("p2", "p1")).isTrue();
        assertThat(state.hasDoorBetween("p0", "p1")).isFalse();
    }

    @Test
    void defensesAreAsynchronousAndReplaceTheDefenseWithAnEvent() {
        state = state(Map.of("p0", List.of(card(21, CardName.FLAMETHROWER)),
                "p1", List.of(card(22, CardName.NO_BARBECUE)), "p2", List.of(), "p3", List.of()));
        Card replacement = card(30, CardName.AXE);
        state.addToDrawPile(List.of(replacement));
        turns.playCard("ROOM", "p0", 21, "p1", null);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.AWAITING_DEFENSE);
        assertThat(state.getPendingDefense().targetId()).isEqualTo("p1");
        turns.defend("ROOM", "p1", 22);
        assertThat(state.isAlive("p1")).isTrue();
        assertThat(state.getHand("p1")).doesNotContain(card(22, CardName.NO_BARBECUE));
        assertThat(state.getHand("p1")).contains(replacement);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    @Test
    void timeoutResolvesAnUnansweredFlamethrower() throws Exception {
        state = state(Map.of("p0", List.of(card(21, CardName.FLAMETHROWER)),
                "p1", List.of(), "p2", List.of(), "p3", List.of()));
        turns.playCard("ROOM", "p0", 21, "p1", null);
        resolveTimeout(state.getPendingDefense());
        assertThat(state.isAlive("p1")).isFalse();
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    @Test
    void movementProtectionCancelsChangePlacesAndRunAwayIgnoresDoors() throws Exception {
        state = state(Map.of("p0", List.of(card(21, CardName.CHANGE_PLACES), card(24, CardName.RUN_AWAY)),
                "p1", List.of(card(22, CardName.IM_FINE_HERE)), "p2", List.of(), "p3", List.of()));
        state.addToDrawPile(List.of(card(30, CardName.AXE), card(31, CardName.WHISKEY)));
        turns.playCard("ROOM", "p0", 21, "p1", null);
        assertThat(state.getPendingDefense().actionCard()).isEqualTo(CardName.CHANGE_PLACES);
        turns.defend("ROOM", "p1", 22);
        assertThat(state.getPosition("p0")).isZero();
        assertThat(state.getPendingDefense()).isNull();

        state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);
        state.setRemainingActions(1);
        state.addDoorBetween("p0", "p3", card(32, CardName.LOCKED_DOOR));
        turns.playCard("ROOM", "p0", 24, "p3", null);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.AWAITING_DEFENSE);
        resolveTimeout(state.getPendingDefense());
        assertThat(state.getPosition("p0")).isEqualTo(3);
    }

    @Test
    void fearAndNoThanksDeclineExchangeAndDefenseCardsAreReplaced() {
        Card replacement = card(30, CardName.AXE);
        state = state(Map.of("p0", List.of(card(21, CardName.AXE)),
                "p1", List.of(card(22, CardName.FEAR)), "p2", List.of(), "p3", List.of()));
        state.addToDrawPile(List.of(replacement));
        state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
        turns.beginExchange("ROOM", "p0", 21);
        turns.defend("ROOM", "p1", 22);
        assertThat(state.getPendingDefense()).isNull();
        assertThat(state.getHand("p1")).contains(replacement);
        assertThat(state.getCurrentTurnPlayerId()).isEqualTo("p1");
        verify(broadcaster).sendPrivateState(eq("p1"), any(GameActionEvent.class));

        state = state(Map.of("p0", List.of(card(41, CardName.AXE)),
                "p1", List.of(card(42, CardName.NO_THANKS)), "p2", List.of(), "p3", List.of()));
        state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
        turns.beginExchange("ROOM", "p0", 41);
        turns.defend("ROOM", "p1", 42);
        assertThat(state.getPendingDefense()).isNull();
        assertThat(state.getCurrentTurnPlayerId()).isEqualTo("p1");
    }

    @Test
    void exchangeDefensesRefuseOrForwardAndDrawReplacement() {
        state = state(Map.of("p0", List.of(card(21, CardName.AXE)),
                "p1", List.of(card(22, CardName.MISSED)), "p2", List.of(card(23, CardName.WHISKEY)),
                "p3", List.of()));
        state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
        turns.beginExchange("ROOM", "p0", 21);
        state.addDoorBetween("p1", "p2", card(24, CardName.LOCKED_DOOR));
        turns.defend("ROOM", "p1", 22);
        assertThat(state.getPendingDefense()).isNull();
        assertThat(state.getCurrentTurnPlayerId()).isEqualTo("p1");
        assertThat(state.hasDoorBetween("p1", "p2")).isTrue();
    }

    @Test
    void exchangeIsBlockedByQuarantineOrDoorAndThingCannotBeRemoved() {
        state = state(Map.of("p0", List.of(card(21, CardName.AXE)),
                "p1", List.of(card(22, CardName.WHISKEY)), "p2", List.of(), "p3", List.of()));
        state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
        state.addDoorBetween("p0", "p1", card(23, CardName.LOCKED_DOOR));
        assertThatThrownBy(() -> turns.exchangeCards("ROOM", "p0", 21, "p1", 22))
                .isInstanceOf(InvalidGameActionException.class);
        Card thing = card(1, CardName.THE_THING);
        assertThat(state.removeCard("p0", 21)).isEqualTo(card(21, CardName.AXE));
        state.addCard("p0", thing);
        assertThatThrownBy(() -> turns.exchangeCards("ROOM", "p0", 1, "p1", 22))
                .isInstanceOf(InvalidGameActionException.class);
    }

    @Test
    void perseveranceLetsPlayerChooseOneOfThreeEventCardsAndThenActAgain() {
        state = state(Map.of("p0", List.of(card(21, CardName.PERSEVERANCE)),
                "p1", List.of(), "p2", List.of(), "p3", List.of()));
        state.addToDrawPile(List.of(card(22, CardName.AXE), card(23, CardName.WHISKEY), card(24, CardName.SUSPICION)));
        turns.playCard("ROOM", "p0", 21, null, null);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.AWAITING_SELECTION);
        int chosen = state.getPendingCardSelection().cardIds().getFirst();
        turns.selectPerseveranceCard("ROOM", "p0", chosen);
        assertThat(state.getHand("p0")).extracting(Card::id).containsExactly(chosen);
        assertThat(state.getDiscardPile()).hasSize(3); // The played Perseverance and the two unchosen cards.
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.PLAY_OR_DISCARD);
    }

    @Test
    void lookAroundReversesDirectionAndSeductionTradesWithAnyPlayerThenEndsTurn() {
        state = state(Map.of("p0", List.of(card(21, CardName.LOOK_AROUND), card(22, CardName.SEDUCTION), card(23, CardName.AXE)),
                "p1", List.of(card(24, CardName.WHISKEY)), "p2", List.of(card(25, CardName.SUSPICION)), "p3", List.of()));
        turns.playCard("ROOM", "p0", 21, null, null);
        assertThat(state.getTurnDirection()).isEqualTo(TurnDirection.COUNTER_CLOCKWISE);
        state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);
        state.setRemainingActions(1);
        turns.playCard("ROOM", "p0", 22, "p2", 23);
        assertThat(state.getPendingDefense().targetId()).isEqualTo("p2");
        turns.acceptExchange("ROOM", "p2", 25);
        assertThat(state.getHand("p0")).contains(card(25, CardName.SUSPICION));
        assertThat(state.getHand("p2")).contains(card(23, CardName.AXE));
        assertThat(state.getCurrentTurnPlayerId()).isEqualTo("p3");
    }

    private ActiveGameState state(Map<String, List<Card>> hands) {
        Map<String, PlayerRole> roles = new LinkedHashMap<>();
        List<String> order = List.of("p0", "p1", "p2", "p3").stream().filter(hands::containsKey).toList();
        for (String id : order) roles.put(id, PlayerRole.HUMAN);
        state = new ActiveGameState("ROOM", RoomStatus.IN_PROGRESS, order, roles, hands,
                List.of(), List.of(), 0, TurnDirection.CLOCKWISE, Map.of(), Map.of(), Instant.now());
        state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);
        when(starts.getActiveGame("ROOM")).thenReturn(Optional.of(state));
        return state;
    }

    private void resolveTimeout(PendingDefense pending) throws Exception {
        Method method = GameTurnService.class.getDeclaredMethod("resolveTimeout", String.class, String.class);
        method.setAccessible(true);
        method.invoke(turns, "ROOM", pending.id());
    }

    private Card card(int id, CardName name) {
        return new Card(id, name, CardType.EVENT, 4, name.getRussianName());
    }
}
