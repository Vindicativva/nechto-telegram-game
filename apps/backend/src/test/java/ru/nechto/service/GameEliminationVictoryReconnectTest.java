package ru.nechto.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import ru.nechto.dto.game.ActiveGameState;
import ru.nechto.dto.game.GameOverEvent;
import ru.nechto.dto.game.PendingDefense;
import ru.nechto.dto.game.PublicGameState;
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

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Модульные тесты выбытия игроков (включая лимит 4 карт «Заражение!» по ТЗ 4.2.8),
 * всех 3 условий победы с событием {@code GAME_OVER} (ТЗ 4.2.9)
 * и 5-минутного реконнекта в активной партии (ТЗ 4.1.2.2).
 */
class GameEliminationVictoryReconnectTest {

    private GameStartService gameStartService;
    private RoomWebSocketBroadcaster broadcaster;
    private RoomJpaRepository roomJpaRepository;
    private GameTurnService turns;
    private ActiveGameState state;

    @BeforeEach
    void setUp() {
        gameStartService = mock(GameStartService.class);
        broadcaster = mock(RoomWebSocketBroadcaster.class);
        roomJpaRepository = mock(RoomJpaRepository.class);
        turns = new GameTurnService(gameStartService, broadcaster, roomJpaRepository);
        ReflectionTestUtils.setField(turns, "defenseTimeoutMillis", 60_000L);
    }

    @AfterEach
    void tearDown() {
        turns.stopTimeouts();
    }

    // ==================== ВЫБЫТИЕ И ЛИМИТ 4 ИНФЕКЦИЙ (ТЗ 4.2.8) ====================

    /**
     * Проверяет правило 4 карт «Заражение!»: игрок с 3 инфекциями, добравший 4-ю инфекцию в начале хода,
     * может сбросить одну инфекцию в фазе 2 и выжить, но если сбрасывает не-инфекцию — немедленно выбывает.
     *
     * <p><b>Предусловия (Given):</b> У {@code p1} (Человек) на руках 3 карты {@code INFECTION} и 1 карта {@code AXE};
     * наверху колоды 4-я карта {@code INFECTION}.</p>
     *
     * <p><b>Действие (When):</b> {@code p1} берёт 4-ю карту {@code INFECTION}, а затем сбрасывает {@code AXE}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> При 5 картах в фазе 2 игрок ещё жив, но после сброса {@code AXE}
     * (остаётся 4 инфекции из 4) игрок выбывает с причиной {@code FOUR_INFECTIONS}, все карты сбрасываются.
     * </p>
     */
    @Test
    @DisplayName("Лимит 4 инфекций: выбытие при 4 картах «Заражение!» после завершения фазы 2")
    void humanWithFourInfectionsAfterDiscardIsEliminated() {
        Card inf1 = event(10, CardName.INFECTION);
        Card inf2 = event(11, CardName.INFECTION);
        Card inf3 = event(12, CardName.INFECTION);
        Card inf4 = event(13, CardName.INFECTION);
        Card axe = event(20, CardName.AXE);

        state = state(
                List.of("thing", "p1", "p2", "p3"),
                Map.of("thing", PlayerRole.THE_THING, "p1", PlayerRole.HUMAN,
                        "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("thing", List.of(event(1, CardName.THE_THING)),
                        "p1", List.of(inf1, inf2, inf3, axe),
                        "p2", List.of(event(21, CardName.WHISKEY)),
                        "p3", List.of(event(22, CardName.SUSPICION))),
                List.of(inf4)
        );
        state.setCurrentTurnIndex(1); // ход p1

        turns.drawCard("ROOM", "p1");
        assertThat(state.isAlive("p1")).isTrue();
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.PLAY_OR_DISCARD);

        turns.discardCard("ROOM", "p1", 20);

        assertThat(state.isAlive("p1")).isFalse();
        assertThat(state.getEliminationReason("p1")).isEqualTo(EliminationReason.FOUR_INFECTIONS);
        assertThat(state.getHand("p1")).isEmpty();
        assertThat(state.getDiscardPile()).contains(axe, inf1, inf2, inf3, inf4);
        // Соседи выбывшего игрока (thing и p2) становятся прямыми соседями
        assertThat(state.areNeighbors("thing", "p2")).isTrue();
        // Ход перешёл дальше
        assertThat(state.getCurrentTurnPlayerId()).isEqualTo("p2");
    }

    /**
     * Проверяет, что игрок с 3 инфекциями выживает, если после добора 4-й инфекции сбрасывает именно её.
     *
     * <p><b>Предусловия (Given):</b> У {@code p1} 3 инфекции + {@code AXE}, наверху колоды 4-я {@code INFECTION}.</p>
     *
     * <p><b>Действие (When):</b> {@code p1} тянет 4-ю {@code INFECTION} и сразу сбрасывает её в фазе 2.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> У {@code p1} остаётся 3 инфекции, игрок остаётся жив.
     * </p>
     */
    @Test
    @DisplayName("Лимит 4 инфекций: игрок выживает, если сбрасывает 4-ю карту «Заражение!» в фазе 2")
    void humanSurvivesIfDiscardingFourthInfectionInPlayPhase() {
        Card inf4 = event(13, CardName.INFECTION);
        state = state(
                List.of("thing", "p1", "p2", "p3"),
                Map.of("thing", PlayerRole.THE_THING, "p1", PlayerRole.HUMAN,
                        "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("thing", List.of(event(1, CardName.THE_THING)),
                        "p1", List.of(event(10, CardName.INFECTION), event(11, CardName.INFECTION),
                                event(12, CardName.INFECTION), event(20, CardName.AXE)),
                        "p2", List.of(), "p3", List.of()),
                List.of(inf4)
        );
        state.setCurrentTurnIndex(1);

        turns.drawCard("ROOM", "p1");
        turns.discardCard("ROOM", "p1", 13);

        assertThat(state.isAlive("p1")).isTrue();
        assertThat(state.getHand("p1")).hasSize(4);
    }

    /**
     * Проверяет иммунитет игрока «Нечто» к выбытию по 4 картам «Заражение!»,
     * а также выбытие «Заражённого» при получении 4-й карты «Заражение!» при обмене.
     *
     * <p><b>Предусловия (Given):</b> У {@code thing} 4 карты «Заражение!», у {@code inf} (Заражённый) 3 карты «Заражение!» + {@code AXE}.</p>
     *
     * <p><b>Действие (When):</b> {@code thing} передаёт 4-ю инфекцию игроку {@code inf} в обмен на {@code AXE}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> {@code thing} остаётся жив несмотря на 4+ инфекций,
     * а {@code inf} немедленно выбывает с причиной {@code FOUR_INFECTIONS}.
     * </p>
     */
    @Test
    @DisplayName("Нечто не выбывает от 4 инфекций; Заражённый выбывает при 4 инфекциях в обмене")
    void thingIsImmuneToFourInfectionsWhileInfectedIsEliminatedOnExchange() {
        Card extraInf = event(14, CardName.INFECTION);
        state = state(
                List.of("thing", "inf", "h1", "h2"),
                Map.of("thing", PlayerRole.THE_THING, "inf", PlayerRole.INFECTED,
                        "h1", PlayerRole.HUMAN, "h2", PlayerRole.HUMAN),
                Map.of("thing", List.of(event(1, CardName.THE_THING), event(15, CardName.INFECTION),
                                event(16, CardName.INFECTION), event(17, CardName.INFECTION), extraInf),
                        "inf", List.of(event(10, CardName.INFECTION), event(11, CardName.INFECTION),
                                event(12, CardName.INFECTION), event(20, CardName.AXE)),
                        "h1", List.of(), "h2", List.of()),
                List.of()
        );
        state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);

        turns.exchangeCards("ROOM", "thing", 14, "inf", 20);

        assertThat(state.isAlive("thing")).isTrue();
        assertThat(state.isAlive("inf")).isFalse();
        assertThat(state.getEliminationReason("inf")).isEqualTo(EliminationReason.FOUR_INFECTIONS);
    }

    // ==================== ВСЕ 3 УСЛОВИЯ ПОБЕДЫ (ТЗ 4.2.9) ====================

    /**
     * Проверяет Условие победы 1: уничтожение «Нечто» картой «Огнемёт» приводит к победе Людей,
     * переводу партии и комнаты в статус {@code FINISHED}, публикации события {@code GAME_OVER}
     * с раскрытием всех ролей и блокировке последующих действий.
     *
     * <p><b>Предусловия (Given):</b> В партии участвуют {@code h1}, {@code thing}, {@code inf}, {@code h2}.
     * В БД существует сущность комнаты в статусе {@code IN_PROGRESS}.</p>
     *
     * <p><b>Действие (When):</b> {@code h1} применяет «Огнемёт» против {@code thing}, защита не сыграна (таймаут).</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Срабатывает победа {@code HUMANS} с причиной {@code THE_THING_ELIMINATED},
     * событие {@code GAME_OVER} раскрывает роли всех игроков, статус в памяти и БД становится {@code FINISHED},
     * повторный ход отклоняется.
     * </p>
     */
    @Test
    @DisplayName("Победа 1: Нечто уничтожено Огнемётом -> победа HUMANS и событие GAME_OVER")
    void victoryCondition1_ThingEliminated_HumansWin() throws Exception {
        RoomEntity roomEntity = new RoomEntity(UUID.randomUUID(), "ROOM", "Партия", "h1",
                RoomStatus.IN_PROGRESS, 4, Instant.now(), Instant.now(), Instant.now());
        when(roomJpaRepository.findByCode("ROOM")).thenReturn(Optional.of(roomEntity));

        state = state(
                List.of("h1", "thing", "inf", "h2"),
                Map.of("h1", PlayerRole.HUMAN, "thing", PlayerRole.THE_THING,
                        "inf", PlayerRole.INFECTED, "h2", PlayerRole.HUMAN),
                Map.of("h1", List.of(event(20, CardName.FLAMETHROWER)),
                        "thing", List.of(event(1, CardName.THE_THING)),
                        "inf", List.of(event(10, CardName.INFECTION)),
                        "h2", List.of(event(21, CardName.AXE))),
                List.of()
        );
        state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);

        turns.playCard("ROOM", "h1", 20, "thing", null);
        resolveDefenseTimeout(state.getPendingDefense());

        assertThat(state.isAlive("thing")).isFalse();
        assertThat(state.getStatus()).isEqualTo(RoomStatus.FINISHED);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.GAME_OVER);
        assertThat(state.getGameOverResult().winnerTeam()).isEqualTo(WinnerTeam.HUMANS);
        assertThat(state.getGameOverResult().victoryCondition()).isEqualTo(VictoryCondition.THE_THING_ELIMINATED);
        assertThat(state.getGameOverResult().winnerPlayerIds()).containsExactlyInAnyOrder("h1", "h2");
        assertThat(state.getGameOverResult().revealedPlayers()).hasSize(4);
        assertThat(roomEntity.getStatus()).isEqualTo(RoomStatus.FINISHED);
        verify(roomJpaRepository).save(roomEntity);

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(broadcaster, atLeastOnce()).broadcastToRoom(eq("ROOM"), captor.capture());
        assertThat(captor.getAllValues()).anySatisfy(e -> {
            assertThat(e).isInstanceOf(GameOverEvent.class);
            GameOverEvent go = (GameOverEvent) e;
            assertThat(go.getWinnerTeam()).isEqualTo(WinnerTeam.HUMANS);
            assertThat(go.getVictoryCondition()).isEqualTo(VictoryCondition.THE_THING_ELIMINATED);
        });

        // Любые дальнейшие действия отклоняются
        assertThatThrownBy(() -> turns.drawCard("ROOM", "h1"))
                .isInstanceOf(InvalidGameActionException.class);
    }

    /**
     * Проверяет Условие победы 2: все выжившие игроки заражены — совместная победа «Нечто» и «Заражённых».
     *
     * <p><b>Предусловия (Given):</b> За столом остались {@code thing}, один {@code INFECTED} и последний {@code HUMAN}.</p>
     *
     * <p><b>Действие (When):</b> {@code thing} передаёт карту «Заражение!» последнему живому {@code HUMAN}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Все выжившие либо Нечто, либо Заражённые -> срабатывает победа
     * {@code THE_THING_AND_INFECTED} с причиной {@code ALL_SURVIVORS_INFECTED} и рассылается {@code GAME_OVER}.
     * </p>
     */
    @Test
    @DisplayName("Победа 2: все выжившие заражены -> победа THE_THING_AND_INFECTED")
    void victoryCondition2_AllSurvivorsInfected_ThingAndInfectedWin() {
        state = state(
                List.of("thing", "inf", "lastHuman", "deadHuman"),
                Map.of("thing", PlayerRole.THE_THING, "inf", PlayerRole.INFECTED,
                        "lastHuman", PlayerRole.HUMAN, "deadHuman", PlayerRole.HUMAN),
                Map.of("thing", List.of(event(1, CardName.THE_THING), event(10, CardName.INFECTION)),
                        "inf", List.of(event(11, CardName.INFECTION)),
                        "lastHuman", List.of(event(20, CardName.AXE)),
                        "deadHuman", List.of()),
                List.of()
        );
        state.setAlive("deadHuman", false);
        state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);

        turns.exchangeCards("ROOM", "thing", 10, "lastHuman", 20);

        assertThat(state.getStatus()).isEqualTo(RoomStatus.FINISHED);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.GAME_OVER);
        assertThat(state.getGameOverResult().winnerTeam()).isEqualTo(WinnerTeam.THE_THING_AND_INFECTED);
        assertThat(state.getGameOverResult().victoryCondition()).isEqualTo(VictoryCondition.ALL_SURVIVORS_INFECTED);
        assertThat(state.getGameOverResult().winnerPlayerIds()).containsExactlyInAnyOrder("thing", "inf", "lastHuman");
    }

    /**
     * Проверяет Условие победы 3: «Нечто» осталось единственным выжившим игроком — единоличная победа «Нечто».
     *
     * <p><b>Предусловия (Given):</b> В игре остались живыми только {@code thing} и последний человек {@code lastHuman}.</p>
     *
     * <p><b>Действие (When):</b> {@code thing} сжигает последнего человека картой «Огнемёт».</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Живых людей и заражённых нет -> срабатывает победа
     * {@code THE_THING} с причиной {@code THE_THING_LAST_SURVIVOR}, единственный победитель — {@code thing}.
     * </p>
     */
    @Test
    @DisplayName("Победа 3: Нечто осталось единственным выжившим -> единоличная победа THE_THING")
    void victoryCondition3_ThingLastSurvivor_ThingWinsSolo() throws Exception {
        state = state(
                List.of("thing", "lastHuman", "dead1", "dead2"),
                Map.of("thing", PlayerRole.THE_THING, "lastHuman", PlayerRole.HUMAN,
                        "dead1", PlayerRole.HUMAN, "dead2", PlayerRole.INFECTED),
                Map.of("thing", List.of(event(1, CardName.THE_THING), event(20, CardName.FLAMETHROWER)),
                        "lastHuman", List.of(event(21, CardName.AXE)),
                        "dead1", List.of(), "dead2", List.of()),
                List.of()
        );
        state.setAlive("dead1", false);
        state.setAlive("dead2", false);
        state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);

        turns.playCard("ROOM", "thing", 20, "lastHuman", null);
        resolveDefenseTimeout(state.getPendingDefense());

        assertThat(state.isAlive("lastHuman")).isFalse();
        assertThat(state.getStatus()).isEqualTo(RoomStatus.FINISHED);
        assertThat(state.getTurnPhase()).isEqualTo(TurnPhase.GAME_OVER);
        assertThat(state.getGameOverResult().winnerTeam()).isEqualTo(WinnerTeam.THE_THING);
        assertThat(state.getGameOverResult().victoryCondition()).isEqualTo(VictoryCondition.THE_THING_LAST_SURVIVOR);
        assertThat(state.getGameOverResult().winnerPlayerIds()).containsExactly("thing");
    }

    // ==================== 5-МИНУТНЫЙ РЕКОННЕКТ В АКТИВНОЙ ПАРТИИ (ТЗ 4.1.2.2) ====================

    /**
     * Проверяет успешный возврат игрока в активную партию в пределах 5-минутного окна:
     * игрок не выбывает, его статус возвращается в {@code ONLINE}, отправляются оба актуальных состояния
     * ({@code GAME_STATE} и персональный {@code PLAYER_PRIVATE_STATE} с картами и ролью).
     *
     * <p><b>Предусловия (Given):</b> Игрок {@code p1} временно отключился 3 минуты назад.</p>
     *
     * <p><b>Действие (When):</b> Проверка таймаута через 3 минуты не трогает игрока, после чего вызывается {@code handlePlayerReconnected}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Игрок остался жив, статус {@code ONLINE}, {@code disconnectedAt == null},
     * в {@code PublicGameState} отражён {@code ONLINE}, в личную очередь отправлено {@code PLAYER_PRIVATE_STATE}.
     * </p>
     */
    @Test
    @DisplayName("Реконнект до 5 минут: восстанавливает ONLINE, карты и роль игрока")
    void reconnectWithinFiveMinutesRestoresPlayerStateAndSavesLife() {
        Card secretCard = event(20, CardName.AXE);
        state = state(
                List.of("thing", "p1", "p2", "p3"),
                Map.of("thing", PlayerRole.THE_THING, "p1", PlayerRole.HUMAN,
                        "p2", PlayerRole.HUMAN, "p3", PlayerRole.HUMAN),
                Map.of("thing", List.of(event(1, CardName.THE_THING)),
                        "p1", List.of(secretCard), "p2", List.of(), "p3", List.of()),
                List.of()
        );

        turns.handlePlayerDisconnected("ROOM", "p1");
        assertThat(state.getConnectionStatus("p1")).isEqualTo(ConnectionStatus.DISCONNECTED);
        assertThat(state.getDisconnectedAt("p1")).isNotNull();

        // Прошло 4 минуты — выбытия нет
        Instant disconnectedAt = state.getDisconnectedAt("p1");
        List<String> timedOutBefore = turns.checkAndProcessReconnectTimeouts(
                "ROOM", Duration.ofMinutes(5), disconnectedAt.plus(Duration.ofMinutes(4)));
        assertThat(timedOutBefore).isEmpty();
        assertThat(state.isAlive("p1")).isTrue();

        // Игрок переподключился
        turns.handlePlayerReconnected("ROOM", "p1");
        assertThat(state.getConnectionStatus("p1")).isEqualTo(ConnectionStatus.ONLINE);
        assertThat(state.getDisconnectedAt("p1")).isNull();
        assertThat(state.isAlive("p1")).isTrue();

        PublicGameState pub = state.toPublicGameState(List.of());
        assertThat(pub.players().stream().filter(p -> "p1".equals(p.telegramId())).findFirst().orElseThrow()
                .connectionStatus()).isEqualTo(ConnectionStatus.ONLINE);

        verify(broadcaster, atLeastOnce()).sendPrivateState(eq("p1"), any());
        verify(broadcaster, atLeastOnce()).broadcastGameState(eq("ROOM"), any());
    }

    /**
     * Проверяет автоматическое выбытие игрока при превышении 5-минутного окна реконнекта:
     * карты сбрасываются, игрок помечается выбывшим ({@code DISCONNECT_TIMEOUT}), ход передаётся следующему.
     * Если по таймауту выбывает «Нечто» — побеждают Люди.
     *
     * <p><b>Предусловия (Given):</b> В активной партии отключились {@code p1} (активный игрок) и {@code thing}.</p>
     *
     * <p><b>Действие (When):</b> Истекают 5 минут для {@code p1}, а затем — для {@code thing}.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> Сначала {@code p1} выбывает с причиной {@code DISCONNECT_TIMEOUT} и ход
     * переходит к {@code p2}; затем выбывает {@code thing}, и Люди побеждают по условию {@code THE_THING_ELIMINATED}.
     * </p>
     */
    @Test
    @DisplayName("Таймаут реконнекта (> 5 минут): выбытие игрока, передача хода и победа при выходе Нечто")
    void reconnectTimeoutAfterFiveMinutesEliminatesPlayerAndTriggersVictoryIfThing() {
        Card p1Card = event(20, CardName.AXE);
        state = state(
                List.of("p1", "p2", "p3", "thing"),
                Map.of("p1", PlayerRole.HUMAN, "p2", PlayerRole.HUMAN,
                        "p3", PlayerRole.HUMAN, "thing", PlayerRole.THE_THING),
                Map.of("p1", List.of(p1Card), "p2", List.of(), "p3", List.of(),
                        "thing", List.of(event(1, CardName.THE_THING))),
                List.of()
        );

        Instant t0 = Instant.now();
        state.markDisconnected("p1", t0);

        // Прошло 5 минут 1 секунда с момента отключения p1
        List<String> eliminated = turns.checkAndProcessReconnectTimeouts(
                "ROOM", Duration.ofMinutes(5), t0.plusSeconds(301));

        assertThat(eliminated).containsExactly("p1");
        assertThat(state.isAlive("p1")).isFalse();
        assertThat(state.getEliminationReason("p1")).isEqualTo(EliminationReason.DISCONNECT_TIMEOUT);
        assertThat(state.getHand("p1")).isEmpty();
        assertThat(state.getDiscardPile()).contains(p1Card);
        assertThat(state.getCurrentTurnPlayerId()).isEqualTo("p2");
        assertThat(state.getStatus()).isEqualTo(RoomStatus.IN_PROGRESS);

        // Теперь отключается Нечто и не возвращается > 5 минут -> победа Людей
        Instant t1 = t0.plus(Duration.ofMinutes(10));
        state.markDisconnected("thing", t1);
        List<String> thingEliminated = turns.checkAndProcessReconnectTimeouts(
                "ROOM", Duration.ofMinutes(5), t1.plus(Duration.ofMinutes(5)));

        assertThat(thingEliminated).containsExactly("thing");
        assertThat(state.isAlive("thing")).isFalse();
        assertThat(state.getStatus()).isEqualTo(RoomStatus.FINISHED);
        assertThat(state.getGameOverResult().winnerTeam()).isEqualTo(WinnerTeam.HUMANS);
        assertThat(state.getGameOverResult().victoryCondition()).isEqualTo(VictoryCondition.THE_THING_ELIMINATED);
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

    private void resolveDefenseTimeout(PendingDefense pending) throws Exception {
        Method method = GameTurnService.class.getDeclaredMethod("resolveTimeout", String.class, String.class);
        method.setAccessible(true);
        method.invoke(turns, "ROOM", pending.id());
    }

    private Card event(int id, CardName name) {
        return new Card(id, name, CardType.EVENT, 4, name.getRussianName());
    }
}
