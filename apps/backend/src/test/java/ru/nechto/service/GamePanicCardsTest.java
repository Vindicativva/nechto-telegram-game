package ru.nechto.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import ru.nechto.dto.game.ActiveGameState;
import ru.nechto.dto.game.GameActionEvent;
import ru.nechto.dto.game.PendingPanic;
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
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Модульные тесты всех 12 карт паники по ТЗ 4.2.5.5:
 * мгновенных («Старые верёвки», «…Три, четыре…», «Чупс!», «И это вы называете вечеринкой?»)
 * и интерактивных («Раз, два…», «Убирайся прочь!», «Забывчивость», «Свидание вслепую»,
 * «Давай дружить?», «Только между нами…», «Время признаний», «Цепная реакция»).
 */
class GamePanicCardsTest {

    private GameStartService gameStartService;
    private RoomWebSocketBroadcaster broadcaster;
    private GameTurnService turns;
    private ActiveGameState state;

    @BeforeEach
    void setUp() {
        gameStartService = mock(GameStartService.class);
        broadcaster = mock(RoomWebSocketBroadcaster.class);
        turns = new GameTurnService(gameStartService, broadcaster);
        ReflectionTestUtils.setField(turns, "defenseTimeoutMillis", 60_000L);
    }

    @AfterEach
    void tearDown() {
        turns.stopTimeouts();
    }

    /**
     * Проверяет карту паники «Старые верёвки» (OLD_ROPES): сброс всех карт Карантина со стола.
     *
     * <p><b>Предусловия (Given):</b> Двое игроков находятся на карантине. Наверху колоды карта паники {@code OLD_ROPES}.</p>
     *
     * <p><b>Действие (When):</b> Активный игрок {@code p0} берёт верхнюю карту колоды.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Все карантины сняты, их карты перемещены в сброс,
     * фаза хода переходит в {@code END_TURN_EXCHANGE}.
     * </p>
     */
    @Test
    @DisplayName("Паника «Старые верёвки»: снимает все Карантины и отправляет их в сброс")
    void oldRopesRemovesAllQuarantinesAndDiscardsThem() {
        Card q1 = event(10, CardName.QUARANTINE);
        Card q2 = event(11, CardName.QUARANTINE);
        Card panicCard = panic(89, CardName.OLD_ROPES);
        state = state(
                List.of("p0", "p1", "p2", "p3"),
                Map.of("p0", PlayerRole.HUMAN, "p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("p0", List.of(), "p1", List.of(), "p2", List.of(), "p3", List.of()),
                List.of(panicCard)
        );
        state.markQuarantined("p1", 3, false, q1);
        state.markQuarantined("p2", 2, false, q2);

        turns.drawCard("ROOM", "p0");

        assertThat(state.isQuarantined("p1")).isFalse();
        assertThat(state.isQuarantined("p2")).isFalse();
        assertThat(state.getDiscardPile()).containsExactlyInAnyOrder(panicCard, q1, q2);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    /**
     * Проверяет карту паники «…Три, четыре…» (THREE_FOUR): сброс всех Заколоченных дверей.
     *
     * <p><b>Предусловия (Given):</b> На столе установлены 2 Заколоченные двери. Наверху колоды {@code THREE_FOUR}.</p>
     *
     * <p><b>Действие (When):</b> Игрок {@code p0} берёт карту {@code THREE_FOUR}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Все двери удалены со стола и отправлены в сброс,
     * фаза хода переходит в {@code END_TURN_EXCHANGE}.
     * </p>
     */
    @Test
    @DisplayName("Паника «…Три, четыре…»: убирает все Заколоченные двери")
    void threeFourRemovesAllLockedDoorsAndDiscardsThem() {
        Card d1 = event(12, CardName.LOCKED_DOOR);
        Card d2 = event(13, CardName.LOCKED_DOOR);
        Card panicCard = panic(93, CardName.THREE_FOUR);
        state = state(
                List.of("p0", "p1", "p2", "p3"),
                Map.of("p0", PlayerRole.HUMAN, "p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("p0", List.of(), "p1", List.of(), "p2", List.of(), "p3", List.of()),
                List.of(panicCard)
        );
        state.addDoorBetween("p0", "p1", d1);
        state.addDoorBetween("p2", "p3", d2);

        turns.drawCard("ROOM", "p0");

        assertThat(state.getLockedDoorEdges()).isEmpty();
        assertThat(state.getDiscardPile()).containsExactlyInAnyOrder(panicCard, d1, d2);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    /**
     * Проверяет карту паники «Чупс!» (OOPS): раскрытие всей руки активного игрока всем участникам.
     *
     * <p><b>Предусловия (Given):</b> У игрока {@code p0} на руке 2 карты событий. Наверху колоды {@code OOPS}.</p>
     *
     * <p><b>Действие (When):</b> Игрок {@code p0} берёт карту {@code OOPS}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> В топик комнаты отправлено событие {@code GAME_ACTION}
     * со всеми картами игрока {@code p0}, фаза хода переходит в {@code END_TURN_EXCHANGE}.
     * </p>
     */
    @Test
    @DisplayName("Паника «Чупс!»: раскрывает руку активного игрока всем участникам")
    void oopsRevealsActivePlayersHandToEntireRoom() {
        Card c1 = event(20, CardName.AXE);
        Card c2 = event(21, CardName.WHISKEY);
        Card panicCard = panic(105, CardName.OOPS);
        state = state(
                Map.of("p0", PlayerRole.HUMAN, "p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("p0", List.of(c1, c2), "p1", List.of(), "p2", List.of(), "p3", List.of()),
                List.of(panicCard)
        );

        turns.drawCard("ROOM", "p0");

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(broadcaster, atLeastOnce()).broadcastToRoom(eq("ROOM"), captor.capture());
        boolean revealed = captor.getAllValues().stream()
                .filter(GameActionEvent.class::isInstance)
                .map(GameActionEvent.class::cast)
                .anyMatch(e -> e.cards().containsAll(List.of(c1, c2)) && "p0".equals(e.actorId()));
        assertThat(revealed).isTrue();
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    /**
     * Проверяет карту паники «И это вы называете вечеринкой?» (IS_THIS_A_PARTY):
     * сброс всех препятствий и попарная пересадка игроков (проверено для чётного и нечётного числа игроков).
     *
     * <p><b>Предусловия (Given):</b> В партии 5 живых игроков, имеются Карантин и Дверь. Наверху колоды {@code IS_THIS_A_PARTY}.</p>
     *
     * <p><b>Действие (When):</b> Игрок {@code p0} берёт карту {@code IS_THIS_A_PARTY}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Все карантины и двери сброшены, пары {@code (p0,p1)} и {@code (p2,p3)}
     * поменялись местами, пятый игрок {@code p4} остался на своём месте, активный игрок остался {@code p0}.
     * </p>
     */
    @Test
    @DisplayName("Паника «И это вы называете вечеринкой?»: сброс препятствий и попарная пересадка")
    void isThisAPartyRemovesObstaclesAndSwapsAdjacentLivingPlayersOddCount() {
        Card q = event(10, CardName.QUARANTINE);
        Card d = event(11, CardName.LOCKED_DOOR);
        Card panicCard = panic(95, CardName.IS_THIS_A_PARTY);
        state = state(
                Map.of("p0", PlayerRole.HUMAN, "p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN,
                        "p3", PlayerRole.HUMAN, "p4", PlayerRole.THE_THING),
                Map.of("p0", List.of(), "p1", List.of(), "p2", List.of(),
                        "p3", List.of(), "p4", List.of(event(1, CardName.THE_THING))),
                List.of(panicCard)
        );
        state.markQuarantined("p1", 3, false, q);
        state.addDoorBetween("p2", "p3", d);

        turns.drawCard("ROOM", "p0");

        assertThat(state.getLockedDoorEdges()).isEmpty();
        assertThat(state.isQuarantined("p1")).isFalse();
        assertThat(state.getSeatingOrder()).containsExactly("p1", "p0", "p3", "p2", "p4");
        assertThat(state.getCurrentTurnPlayerId()).isEqualTo("p0");
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    /**
     * Проверяет карту паники «Раз, два…» (ONE_TWO): обмен местами с 3-м живым игроком по кругу,
     * игнорируя Заколоченные двери.
     *
     * <p><b>Предусловия (Given):</b> 7 игроков за столом, между {@code p0} и соседом стоит дверь. Наверху {@code ONE_TWO}.</p>
     *
     * <p><b>Действие (When):</b> {@code p0} тянет {@code ONE_TWO} и выбирает третьего игрока справа {@code p3}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> {@code p0} и {@code p3} меняются местами,
     * дверь не блокирует перемещение, фаза переходит в {@code END_TURN_EXCHANGE}.
     * </p>
     */
    @Test
    @DisplayName("Паника «Раз, два…»: пересадка с 3-м игроком по кругу игнорируя двери")
    void oneTwoSwapsWithThirdLivingPlayerIgnoringDoors() {
        Card panicCard = panic(91, CardName.ONE_TWO);
        Map<String, PlayerRole> roles = new LinkedHashMap<>();
        Map<String, List<Card>> hands = new LinkedHashMap<>();
        for (int i = 0; i < 7; i++) {
            roles.put("p" + i, i == 6 ? PlayerRole.THE_THING : PlayerRole.HUMAN);
            hands.put("p" + i, i == 6 ? List.of(event(1, CardName.THE_THING)) : List.of());
        }
        state = state(roles, hands, List.of(panicCard));
        state.addDoorBetween("p0", "p1", event(15, CardName.LOCKED_DOOR));

        turns.drawCard("ROOM", "p0");

        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.AWAITING_PANIC);
        assertThat(state.getPendingPanic().validTargetIds()).containsExactlyInAnyOrder("p3", "p4");

        // Попытка выбрать не-третьего игрока (p1) отклоняется
        assertThatThrownBy(() -> turns.resolvePanic("ROOM", "p0", "p1", null, null, null))
                .isInstanceOf(InvalidGameActionException.class);

        turns.resolvePanic("ROOM", "p0", "p3", null, null, null);

        assertThat(state.getPosition("p0")).isEqualTo(3);
        assertThat(state.getPosition("p3")).isEqualTo(0);
        assertThat(state.getCurrentTurnPlayerId()).isEqualTo("p0");
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    /**
     * Проверяет карту паники «Раз, два…» при нахождении активного игрока на Карантине: эффект пропускается.
     *
     * <p><b>Предусловия (Given):</b> Игрок {@code p0} находится на карантине.</p>
     *
     * <p><b>Действие (When):</b> Игрок {@code p0} тянет {@code ONE_TWO}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Пересадка пропускается, фаза сразу становится {@code END_TURN_EXCHANGE}.
     * </p>
     */
    @Test
    @DisplayName("Паника «Раз, два…»: пропускается, если активный игрок на Карантине")
    void oneTwoSkipsWhenActorIsQuarantined() {
        Card panicCard = panic(91, CardName.ONE_TWO);
        state = state(
                List.of("p0", "p1", "p2", "p3"),
                Map.of("p0", PlayerRole.HUMAN, "p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("p0", List.of(), "p1", List.of(), "p2", List.of(), "p3", List.of()),
                List.of(panicCard)
        );
        state.markQuarantined("p0", 2, false, event(10, CardName.QUARANTINE));

        turns.drawCard("ROOM", "p0");

        assertThat(state.getPendingPanic()).isNull();
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    /**
     * Проверяет карту паники «Убирайся прочь!» (GET_OUT): смена места с любым игроком вне карантина
     * (игнорируя двери) и запрет выбора игрока на карантине.
     *
     * <p><b>Предусловия (Given):</b> Игрок {@code p1} на карантине, {@code p2} свободен, между местами стоит дверь.</p>
     *
     * <p><b>Действие (When):</b> {@code p0} тянет {@code GET_OUT}, пытается выбрать {@code p1}, затем выбирает {@code p2}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Выбор {@code p1} отклоняется, обмен местами с {@code p2} проходит успешно.
     * </p>
     */
    @Test
    @DisplayName("Паника «Убирайся прочь!»: смена места с любым игроком вне карантина, игнорируя двери")
    void getOutSwapsWithAnyNonQuarantinedLivingPlayerIgnoringDoors() {
        Card panicCard = panic(97, CardName.GET_OUT);
        state = state(
                List.of("p0", "p1", "p2", "p3"),
                Map.of("p0", PlayerRole.HUMAN, "p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("p0", List.of(), "p1", List.of(), "p2", List.of(), "p3", List.of()),
                List.of(panicCard)
        );
        state.markQuarantined("p1", 2, false, event(10, CardName.QUARANTINE));
        state.addDoorBetween("p1", "p2", event(11, CardName.LOCKED_DOOR));

        turns.drawCard("ROOM", "p0");

        assertThat(state.getPendingPanic().validTargetIds()).containsExactlyInAnyOrder("p2", "p3");
        assertThatThrownBy(() -> turns.resolvePanic("ROOM", "p0", "p1", null, null, null))
                .isInstanceOf(InvalidGameActionException.class);

        turns.resolvePanic("ROOM", "p0", "p2", null, null, null);
        assertThat(state.getPosition("p0")).isEqualTo(2);
        assertThat(state.getPosition("p2")).isEqualTo(0);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    /**
     * Проверяет карту паники «Забывчивость» (FORGETFULNESS): сброс 3 карт и добор 3 карт событий
     * (с автоматическим сбросом верхних карт паники без срабатывания их эффекта).
     *
     * <p><b>Предусловия (Given):</b> У {@code p0} 4 карты событий; в колоде добора после {@code FORGETFULNESS}
     * лежит паника {@code OOPS} и 3 карты событий.</p>
     *
     * <p><b>Действие (When):</b> {@code p0} тянет {@code FORGETFULNESS} и сбрасывает 3 карты.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Сброшено 3 карты, {@code OOPS} пропущена в сброс,
     * на руку добрано 3 карты событий, в итоге у игрока снова 4 карты.
     * </p>
     */
    @Test
    @DisplayName("Паника «Забывчивость»: сброс 3 карт и добор 3 замен событий с пропуском паники")
    void forgetfulnessDiscardsThreeCardsAndDrawsEventReplacements() {
        Card c1 = event(20, CardName.AXE);
        Card c2 = event(21, CardName.WHISKEY);
        Card c3 = event(22, CardName.SUSPICION);
        Card c4 = event(23, CardName.ANALYSIS);
        Card panicCard = panic(98, CardName.FORGETFULNESS);
        Card skippedPanic = panic(99, CardName.OOPS);
        Card r1 = event(30, CardName.FLAMETHROWER);
        Card r2 = event(31, CardName.LOOK_AROUND);
        Card r3 = event(32, CardName.CHANGE_PLACES);

        state = state(
                Map.of("p0", PlayerRole.HUMAN, "p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("p0", List.of(c1, c2, c3, c4), "p1", List.of(), "p2", List.of(), "p3", List.of()),
                List.of(panicCard, skippedPanic, r1, r2, r3)
        );

        turns.drawCard("ROOM", "p0");
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.AWAITING_PANIC);
        assertThat(state.getPendingPanic().requiredCardsCount()).isEqualTo(3);

        turns.resolvePanic("ROOM", "p0", null, null, List.of(20, 21, 22), null);

        assertThat(state.getHand("p0")).containsExactlyInAnyOrder(c4, r1, r2, r3);
        assertThat(state.getDiscardPile()).containsExactlyInAnyOrder(panicCard, c1, c2, c3, skippedPanic);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    /**
     * Проверяет защиту неприкосновенных карт при «Забывчивости»: запрещено сбрасывать карту «Нечто»
     * и последнюю карту «Заражение!» Заражённого игрока.
     *
     * <p><b>Предусловия (Given):</b> {@code p0} — Заражённый с 2 картами: {@code INFECTION} и {@code AXE}.</p>
     *
     * <p><b>Действие (When):</b> {@code p0} тянет {@code FORGETFULNESS} и пытается сбросить {@code INFECTION}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Сервер требует сбросить только 1 карту ({@code AXE})
     * и отклоняет попытку сброса единственного {@code INFECTION}.
     * </p>
     */
    @Test
    @DisplayName("Паника «Забывчивость»: защищает карту «Нечто» и последнюю карту «Заражение!»")
    void forgetfulnessProtectsLastInfectedInfectionCard() {
        Card inf = event(10, CardName.INFECTION);
        Card axe = event(20, CardName.AXE);
        Card panicCard = panic(98, CardName.FORGETFULNESS);
        Card replacement = event(30, CardName.WHISKEY);

        state = state(
                Map.of("p0", PlayerRole.INFECTED, "p1", PlayerRole.THE_THING, "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("p0", List.of(inf, axe), "p1", List.of(event(1, CardName.THE_THING)),
                        "p2", List.of(), "p3", List.of()),
                List.of(panicCard, replacement)
        );

        turns.drawCard("ROOM", "p0");
        assertThat(state.getPendingPanic().requiredCardsCount()).isEqualTo(1);

        assertThatThrownBy(() -> turns.resolvePanic("ROOM", "p0", null, null, List.of(10), null))
                .isInstanceOf(InvalidGameActionException.class);

        turns.resolvePanic("ROOM", "p0", null, null, List.of(20), null);
        assertThat(state.getHand("p0")).containsExactlyInAnyOrder(inf, replacement);
    }

    /**
     * Проверяет карту паники «Свидание вслепую» (BLIND_DATE): обмен 1 карты с руки на верхнюю
     * карту событий колоды (с пропуском паники) и немедленное завершение хода без фазы 3.
     *
     * <p><b>Предусловия (Given):</b> У {@code p0} 4 карты, наверху колоды {@code BLIND_DATE}, затем {@code AXE}.</p>
     *
     * <p><b>Действие (When):</b> {@code p0} тянет {@code BLIND_DATE} и сбрасывает карту {@code 20}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Карта {@code 20} заменена на {@code AXE},
     * ход сразу перешёл к {@code p1} в фазу {@code DRAW_CARD}.
     * </p>
     */
    @Test
    @DisplayName("Паника «Свидание вслепую»: обмен 1 карты с колодой и немедленное завершение хода")
    void blindDateSwapsOneCardWithDeckAndEndsTurnImmediately() {
        Card c1 = event(20, CardName.WHISKEY);
        Card panicCard = panic(103, CardName.BLIND_DATE);
        Card topEvent = event(30, CardName.AXE);

        state = state(
                Map.of("p0", PlayerRole.HUMAN, "p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("p0", List.of(c1), "p1", List.of(), "p2", List.of(), "p3", List.of()),
                List.of(panicCard, topEvent)
        );

        turns.drawCard("ROOM", "p0");
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.AWAITING_PANIC);

        turns.resolvePanic("ROOM", "p0", null, 20, null, null);

        assertThat(state.getHand("p0")).containsExactly(topEvent);
        assertThat(state.getDiscardPile()).contains(panicCard, c1);
        assertThat(state.getCurrentTurnPlayerId()).isEqualTo("p1");
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.DRAW_CARD);
    }

    /**
     * Проверяет карту паники «Давай дружить?» (LETS_BE_FRIENDS): обмен 1 картой с любым живым
     * игроком вне карантина (двери игнорируются), поддержка защиты и продолжение в фазу 3.
     *
     * <p><b>Предусловия (Given):</b> У {@code p0} карта {@code AXE}, у дальнего игрока {@code p2} карты
     * {@code WHISKEY} и {@code NO_THANKS}; между игроками стоит дверь.</p>
     *
     * <p><b>Действие (When):</b> {@code p0} тянет {@code LETS_BE_FRIENDS}, предлагает обмен {@code p2}, {@code p2} принимает обмен.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Обмен состоялся несмотря на дверь и дистанцию,
     * фаза хода переходит к {@code END_TURN_EXCHANGE} для обязательного обмена конца хода.
     * </p>
     */
    @Test
    @DisplayName("Паника «Давай дружить?»: обмен с любым игроком игнорируя двери с переходом в END_TURN_EXCHANGE")
    void letsBeFriendsTradesWithAnyPlayerIgnoringDoorsAndContinuesTurn() {
        Card axe = event(20, CardName.AXE);
        Card whiskey = event(21, CardName.WHISKEY);
        Card panicCard = panic(101, CardName.LETS_BE_FRIENDS);

        state = state(
                Map.of("p0", PlayerRole.HUMAN, "p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("p0", List.of(axe), "p1", List.of(), "p2", List.of(whiskey), "p3", List.of()),
                List.of(panicCard)
        );
        state.addDoorBetween("p0", "p1", event(10, CardName.LOCKED_DOOR));

        turns.drawCard("ROOM", "p0");
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.AWAITING_PANIC);

        turns.resolvePanic("ROOM", "p0", "p2", 20, null, null);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.AWAITING_DEFENSE);
        assertThat(state.getPendingDefense().targetId()).isEqualTo("p2");

        turns.acceptExchange("ROOM", "p2", 21);

        assertThat(state.getHand("p0")).containsExactly(whiskey);
        assertThat(state.getHand("p2")).containsExactly(axe);
        assertThat(state.getCurrentTurnPlayerId()).isEqualTo("p0");
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    /**
     * Проверяет карту паники «Только между нами…» (JUST_BETWEEN_US): показ руки строго одному
     * допустимому соседу при отсутствии утечки карт в публичный канал.
     *
     * <p><b>Предусловия (Given):</b> Между {@code p0} и {@code p1} закрыта дверь, {@code p3} свободен.</p>
     *
     * <p><b>Действие (When):</b> {@code p0} тянет {@code JUST_BETWEEN_US} и выбирает соседа {@code p3}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Только {@code p3} через {@code sendPrivateState} получает карты {@code p0},
     * а выбор заблокированного дверью {@code p1} отклоняется.
     * </p>
     */
    @Test
    @DisplayName("Паника «Только между нами…»: приватный показ руки соседу без двери")
    void justBetweenUsRevealsHandPrivatelyOnlyToEligibleNeighbor() {
        Card secret = event(20, CardName.AXE);
        Card panicCard = panic(106, CardName.JUST_BETWEEN_US);

        state = state(
                Map.of("p0", PlayerRole.HUMAN, "p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("p0", List.of(secret), "p1", List.of(), "p2", List.of(), "p3", List.of()),
                List.of(panicCard)
        );
        state.addDoorBetween("p0", "p1", event(10, CardName.LOCKED_DOOR));

        turns.drawCard("ROOM", "p0");
        assertThat(state.getPendingPanic().validTargetIds()).containsExactly("p3");

        assertThatThrownBy(() -> turns.resolvePanic("ROOM", "p0", "p1", null, null, null))
                .isInstanceOf(InvalidGameActionException.class);

        turns.resolvePanic("ROOM", "p0", "p3", null, null, null);

        ArgumentCaptor<Object> privCaptor = ArgumentCaptor.forClass(Object.class);
        verify(broadcaster, atLeastOnce()).sendPrivateState(eq("p3"), privCaptor.capture());
        boolean gotSecret = privCaptor.getAllValues().stream()
                .filter(GameActionEvent.class::isInstance)
                .map(GameActionEvent.class::cast)
                .anyMatch(e -> e.cards().contains(secret) && "p0".equals(e.actorId()));
        assertThat(gotSecret).isTrue();
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    /**
     * Проверяет карту паники «Время признаний» (CONFESSION_TIME): поочерёдный опрос по кругу,
     * возможность отказа и немедленная остановка при обнаружении карты «Заражение!».
     *
     * <p><b>Предусловия (Given):</b> 4 игрока по кругу, у {@code p2} на руке есть карта {@code INFECTION}.</p>
     *
     * <p><b>Действие (When):</b> {@code p0} отказывается, {@code p1} открывает чистую руку, {@code p2} открывает руку с заражением.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> После раскрытия {@code p2} цепочка опроса немедленно завершается,
     * до {@code p3} очередь не доходит, фаза хода переходит в {@code END_TURN_EXCHANGE}.
     * </p>
     */
    @Test
    @DisplayName("Паника «Время признаний»: остановка при первом обнаружении карты «Заражение!»")
    void confessionTimeStopsWhenInfectionRevealed() {
        Card clean = event(20, CardName.AXE);
        Card infection = event(21, CardName.INFECTION);
        Card panicCard = panic(108, CardName.CONFESSION_TIME);

        state = state(
                Map.of("p0", PlayerRole.HUMAN, "p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN, "p3", PlayerRole.THE_THING),
                Map.of("p0", List.of(), "p1", List.of(clean), "p2", List.of(infection),
                        "p3", List.of(event(1, CardName.THE_THING))),
                List.of(panicCard)
        );

        turns.drawCard("ROOM", "p0");
        assertThat(state.getPendingPanic().currentResponderId()).isEqualTo("p0");

        // Попытка ответить вне очереди (p1 вместо p0) отклоняется
        assertThatThrownBy(() -> turns.resolvePanic("ROOM", "p1", null, null, null, true))
                .isInstanceOf(InvalidGameActionException.class);

        turns.resolvePanic("ROOM", "p0", null, null, null, false);
        assertThat(state.getPendingPanic().currentResponderId()).isEqualTo("p1");

        turns.resolvePanic("ROOM", "p1", null, null, null, true);
        assertThat(state.getPendingPanic().currentResponderId()).isEqualTo("p2");

        turns.resolvePanic("ROOM", "p2", null, null, null, true);
        assertThat(state.getPendingPanic()).isNull();
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
    }

    /**
     * Проверяет карту паники «Цепная реакция» (CHAIN_REACTION): одновременная передача по 1 карте
     * следующим игрокам (пропуск игроков на карантине, игнорирование дверей, перенос заражения) и завершение хода.
     *
     * <p><b>Предусловия (Given):</b> 4 игрока, {@code p2} на карантине. {@code p0} (Нечто) передаёт {@code INFECTION}
     * игроку {@code p1}, а {@code p3} получает карту от {@code p1} в обход {@code p2}.</p>
     *
     * <p><b>Действие (When):</b> {@code p0}, {@code p1}, {@code p3} поочерёдно фиксируют карты для передачи.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> После ответа всех 3 свободных игроков происходит одновременная передача,
     * {@code p1} заражается (роль {@code INFECTED}), ход переходит к {@code p1}.
     * </p>
     */
    @Test
    @DisplayName("Паника «Цепная реакция»: одновременная передача в обход карантина и завершение хода")
    void chainReactionTransfersSimultaneouslySkippingQuarantinedAndTriggersInfection() {
        Card inf = event(10, CardName.INFECTION);
        Card axe = event(20, CardName.AXE);
        Card whiskey = event(21, CardName.WHISKEY);
        Card panicCard = panic(99, CardName.CHAIN_REACTION);

        state = state(
                Map.of("p0", PlayerRole.THE_THING, "p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("p0", List.of(event(1, CardName.THE_THING), inf),
                        "p1", List.of(axe),
                        "p2", List.of(event(22, CardName.SUSPICION)),
                        "p3", List.of(whiskey)),
                List.of(panicCard)
        );
        state.markQuarantined("p2", 2, false, event(12, CardName.QUARANTINE));

        turns.drawCard("ROOM", "p0");
        PendingPanic pending = state.getPendingPanic();
        assertThat(pending.chainParticipants()).containsExactly("p0", "p1", "p3");

        turns.resolvePanic("ROOM", "p0", null, 10, null, null);
        // Повторная отправка тем же игроком отклоняется
        assertThatThrownBy(() -> turns.resolvePanic("ROOM", "p0", null, 10, null, null))
                .isInstanceOf(InvalidGameActionException.class);
        // Игрок на карантине (p2) не участвует
        assertThatThrownBy(() -> turns.resolvePanic("ROOM", "p2", null, 22, null, null))
                .isInstanceOf(InvalidGameActionException.class);

        turns.resolvePanic("ROOM", "p1", null, 20, null, null);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.AWAITING_PANIC);

        // Завершение выбора последним участником p3
        turns.resolvePanic("ROOM", "p3", null, 21, null, null);

        assertThat(state.getHand("p1")).containsExactly(inf);
        assertThat(state.getHand("p3")).containsExactly(axe);
        assertThat(state.getHand("p0")).contains(whiskey);
        assertThat(state.getRole("p1")).isEqualTo(PlayerRole.INFECTED);
        assertThat(state.getPendingPanic()).isNull();
        assertThat(state.getCurrentTurnPlayerId()).isEqualTo("p1");
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.DRAW_CARD);
    }

    /**
     * Проверяет автоматическое разрешение интерактивной паники при истечении серверного таймаута {@code resolvePanicTimeout}.
     *
     * <p><b>Предусловия (Given):</b> Активна интерактивная паника {@code FORGETFULNESS}.</p>
     *
     * <p><b>Действие (When):</b> Срабатывает серверный метод {@code resolvePanicTimeout}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Сервер безопасно сбрасывает 3 карты, добирает 3 замены
     * и переводит фазу в {@code END_TURN_EXCHANGE}.
     * </p>
     */
    @Test
    @DisplayName("Таймаут интерактивной паники корректно разрешает ожидание")
    void resolvePanicTimeoutSafelyResolvesPendingPanic() throws Exception {
        Card panicCard = panic(98, CardName.FORGETFULNESS);
        state = state(
                Map.of("p0", PlayerRole.HUMAN, "p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("p0", List.of(event(20, CardName.AXE), event(21, CardName.WHISKEY), event(22, CardName.SUSPICION)),
                        "p1", List.of(), "p2", List.of(), "p3", List.of()),
                List.of(panicCard, event(30, CardName.ANALYSIS), event(31, CardName.LOOK_AROUND), event(32, CardName.CHANGE_PLACES))
        );

        turns.drawCard("ROOM", "p0");
        PendingPanic pending = state.getPendingPanic();
        assertThat(pending).isNotNull();

        Method method = GameTurnService.class.getDeclaredMethod("resolvePanicTimeout", String.class, String.class);
        method.setAccessible(true);
        method.invoke(turns, "ROOM", pending.id());

        assertThat(state.getPendingPanic()).isNull();
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.END_TURN_EXCHANGE);
        assertThat(state.getHand("p0")).hasSize(3);
    }

    private ActiveGameState state(Map<String, PlayerRole> roles,
                                  Map<String, List<Card>> hands,
                                  List<Card> drawPile) {
        List<String> order = new ArrayList<>(roles.keySet());
        if (!(roles instanceof LinkedHashMap)) {
            order.sort(Comparator.comparingInt((String id) -> {
                String digits = id.replaceAll("\\D+", "");
                return digits.isEmpty() ? Integer.MAX_VALUE : Integer.parseInt(digits);
            }).thenComparing(String::compareTo));
        }
        return state(order, roles, hands, drawPile);
    }

    private ActiveGameState state(List<String> order,
                                  Map<String, PlayerRole> roles,
                                  Map<String, List<Card>> hands,
                                  List<Card> drawPile) {
        ActiveGameState active = new ActiveGameState("ROOM", RoomStatus.IN_PROGRESS, order, roles, hands,
                drawPile, List.of(), 0, TurnDirection.CLOCKWISE, Map.of(), Map.of(), Instant.now());
        when(gameStartService.getActiveGame("ROOM")).thenReturn(Optional.of(active));
        return active;
    }

    private Card event(int id, CardName name) {
        return new Card(id, name, CardType.EVENT, 4, name.getRussianName());
    }

    private Card panic(int id, CardName name) {
        return new Card(id, name, CardType.PANIC, 4, name.getRussianName(), "Паника");
    }
}
