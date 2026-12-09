package ru.nechto.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ru.nechto.dto.game.ActiveGameState;
import ru.nechto.exception.InvalidGameActionException;
import ru.nechto.model.Card;
import ru.nechto.model.CardName;
import ru.nechto.model.CardType;
import ru.nechto.model.PlayerRole;
import ru.nechto.model.RoomStatus;
import ru.nechto.model.TurnDirection;
import ru.nechto.model.TurnPhase;
import ru.nechto.websocket.RoomWebSocketBroadcaster;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GameTurnServiceTest {
    private GameStartService gameStartService;
    private GameTurnService gameTurnService;
    private ActiveGameState state;

    @BeforeEach
    void setUp() {
        gameStartService = mock(GameStartService.class);
        gameTurnService = new GameTurnService(gameStartService, mock(RoomWebSocketBroadcaster.class));
    }

    @Test
    void completesDrawDiscardExchangeAndMovesToNextPlayer() {
        Card drawn = card(10, CardName.AXE);
        state = state(Map.of("thing", PlayerRole.THE_THING, "human", PlayerRole.HUMAN),
                Map.of("thing", List.of(card(1, CardName.THE_THING), card(2, CardName.AXE)),
                        "human", List.of(card(3, CardName.WHISKEY))), List.of(drawn), List.of());
        turnTo("thing");
        gameTurnService.drawCard("ROOM", "thing");
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.PLAY_OR_DISCARD);
        gameTurnService.playOrDiscard("ROOM", "thing", 10);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
        gameTurnService.exchangeCards("ROOM", "thing", 2, "human", 3);
        assertThat(state.getCurrentTurnPlayerId()).isEqualTo("human");
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.DRAW_CARD);
        assertThat(state.getDiscardPile()).contains(drawn);
    }

    @Test
    void rejectsActionOutOfTurnOrWrongPhase() {
        state = state(Map.of("thing", PlayerRole.THE_THING, "human", PlayerRole.HUMAN),
                Map.of("thing", List.of(), "human", List.of()), List.of(card(1, CardName.AXE)), List.of());
        turnTo("thing");
        assertThatThrownBy(() -> gameTurnService.drawCard("ROOM", "human"))
                .isInstanceOf(InvalidGameActionException.class);
        gameTurnService.drawCard("ROOM", "thing");
        assertThatThrownBy(() -> gameTurnService.drawCard("ROOM", "thing"))
                .isInstanceOf(InvalidGameActionException.class);
    }

    @Test
    void reshufflesDiscardPileWhenDrawPileIsEmpty() {
        Card first = card(1, CardName.AXE);
        Card second = card(2, CardName.WHISKEY);
        state = state(Map.of("thing", PlayerRole.THE_THING), Map.of("thing", List.of()),
                List.of(), List.of(first, second));
        Card drawn = state.drawTopCard(new Random(7));
        assertThat(drawn).isIn(first, second);
        assertThat(state.getDrawPile()).hasSize(1);
        assertThat(state.getDiscardPile()).isEmpty();
    }

    @Test
    void drawingInfectionDoesNotInfectHuman() {
        Card infection = card(8, CardName.INFECTION);
        state = state(Map.of("human", PlayerRole.HUMAN), Map.of("human", List.of()), List.of(infection), List.of());
        turnTo("human");
        gameTurnService.drawCard("ROOM", "human");
        assertThat(state.getRole("human")).isEqualTo(PlayerRole.HUMAN);
    }

    @Test
    void infectionGivenByTheThingInfectsHuman() {
        state = state(Map.of("thing", PlayerRole.THE_THING, "human", PlayerRole.HUMAN),
                Map.of("thing", List.of(card(1, CardName.INFECTION)), "human", List.of(card(2, CardName.AXE))),
                List.of(), List.of());
        turnTo("thing");
        state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
        gameTurnService.exchangeCards("ROOM", "thing", 101, "human", 2);
        assertThat(state.getRole("human")).isEqualTo(PlayerRole.INFECTED);
    }

    @Test
    void humanCannotPassInfectionAndFailedExchangeIsAtomic() {
        Card infection = card(1, CardName.INFECTION);
        state = state(Map.of("human", PlayerRole.HUMAN, "other", PlayerRole.HUMAN),
                Map.of("human", List.of(infection), "other", List.of(card(2, CardName.AXE))), List.of(), List.of());
        turnTo("human");
        state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
        assertThatThrownBy(() -> gameTurnService.exchangeCards("ROOM", "human", 101, "other", 2))
                .isInstanceOf(InvalidGameActionException.class);
        assertThat(state.getHand("human")).containsExactly(infection);
    }

    @Test
    void infectedMustKeepOneInfectionAndCanPassExtraOnlyToTheThing() {
        state = state(Map.of("infected", PlayerRole.INFECTED, "thing", PlayerRole.THE_THING,
                        "human", PlayerRole.HUMAN),
                Map.of("infected", List.of(card(1, CardName.INFECTION), card(2, CardName.INFECTION)),
                        "thing", List.of(card(3, CardName.AXE)), "human", List.of(card(4, CardName.WHISKEY))),
                List.of(), List.of());
        turnTo("infected");
        state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
        assertThatThrownBy(() -> gameTurnService.exchangeCards("ROOM", "infected", 101, "human", 4))
                .isInstanceOf(InvalidGameActionException.class);
        gameTurnService.exchangeCards("ROOM", "infected", 101, "thing", 3);
        assertThat(state.getHand("infected")).filteredOn(Card::isInfection).hasSize(1);
    }

    @Test
    void cannotPlayOrDiscardTheThingCard() {
        state = state(Map.of("thing", PlayerRole.THE_THING),
                Map.of("thing", List.of(card(1, CardName.THE_THING))), List.of(), List.of());
        state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);
        assertThatThrownBy(() -> gameTurnService.playOrDiscard("ROOM", "thing", 1))
                .isInstanceOf(InvalidGameActionException.class);
    }

    @Test
    void cannotPassTheThingCardDuringExchange() {
        state = state(Map.of("thing", PlayerRole.THE_THING, "human", PlayerRole.HUMAN),
                Map.of("thing", List.of(card(1, CardName.THE_THING)), "human", List.of(card(2, CardName.AXE))),
                List.of(), List.of());
        turnTo("thing");
        state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);
        assertThatThrownBy(() -> gameTurnService.exchangeCards("ROOM", "thing", 1, "human", 2))
                .isInstanceOf(InvalidGameActionException.class);
        assertThat(state.getHand("thing")).extracting(Card::id).containsExactly(1);
    }

    private ActiveGameState state(Map<String, PlayerRole> roles, Map<String, List<Card>> hands,
                                  List<Card> drawPile, List<Card> discardPile) {
        List<String> order = List.copyOf(roles.keySet());
        ActiveGameState active = new ActiveGameState("ROOM", RoomStatus.IN_PROGRESS, order, roles, hands,
                drawPile, discardPile, 0, TurnDirection.CLOCKWISE, Map.of(), Map.of(), Instant.now());
        when(gameStartService.getActiveGame("ROOM")).thenReturn(Optional.of(active));
        return active;
    }

    private void turnTo(String playerId) {
        state.setCurrentTurnIndex(state.getPosition(playerId));
    }

    private Card card(int id, CardName name) {
        int cardId = id == 1 && !name.isTheThing() ? 101 : id;
        return new Card(cardId, name, CardType.EVENT, 4, name.getRussianName());
    }
}
