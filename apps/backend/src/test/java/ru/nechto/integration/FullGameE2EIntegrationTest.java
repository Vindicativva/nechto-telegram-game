package ru.nechto.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.messaging.converter.StringMessageConverter;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import ru.nechto.dto.game.ActiveGameState;
import ru.nechto.model.Card;
import ru.nechto.model.CardName;
import ru.nechto.model.CardType;
import ru.nechto.model.ConnectionStatus;
import ru.nechto.model.PlayerRole;
import ru.nechto.model.RoomStatus;
import ru.nechto.model.TurnPhase;
import ru.nechto.repository.jpa.RoomJpaRepository;
import ru.nechto.repository.jpa.RoomParticipantJpaRepository;
import ru.nechto.service.GameStartService;
import ru.nechto.service.GameTurnService;
import ru.nechto.service.RoomService;

import java.lang.reflect.Field;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Сквозные E2E-интеграционные тесты полной игровой партии (REST + WebSocket/STOMP + БД):
 * от создания комнаты в лобби и подключения 4 игроков до финального события {@code GAME_OVER}
 * по всем 3 условиям победы, включая карты паники, защиту, реконнект и лимит 4 инфекций.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class FullGameE2EIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private RoomService roomService;

    @Autowired
    private GameStartService gameStartService;

    @Autowired
    private GameTurnService gameTurnService;

    @Autowired
    private RoomJpaRepository roomJpaRepository;

    @Autowired
    private RoomParticipantJpaRepository participantJpaRepository;

    @Autowired
    private ObjectMapper objectMapper;

    private HttpClient httpClient;
    private WebSocketStompClient stompClient;
    private final List<StompSession> openSessions = new ArrayList<>();

    @BeforeEach
    void setUp() {
        participantJpaRepository.deleteAll();
        roomJpaRepository.deleteAll();
        httpClient = HttpClient.newHttpClient();
        stompClient = new WebSocketStompClient(new StandardWebSocketClient());
        stompClient.setMessageConverter(new StringMessageConverter());
    }

    @AfterEach
    void tearDown() {
        for (StompSession s : openSessions) {
            if (s != null && s.isConnected()) {
                s.disconnect();
            }
        }
        openSessions.clear();
        if (stompClient != null) {
            stompClient.stop();
        }
    }

    /**
     * Проверяет полный сквозной сценарий партии от создания комнаты до победы Людей ({@code HUMANS}):
     * создание и вход через REST API, старт по STOMP, ходы с добором, сбросом карты защиты,
     * разрешением паники, отражением обмена, применением «Огнемёта» с {@code /accept-action}
     * и финальной рассылкой {@code GAME_OVER}.
     *
     * <p><b>Предусловия (Given):</b> Пустая БД, 4 клиента готовы создать комнату по REST и подключиться к STOMP.</p>
     *
     * <p><b>Действие (When):</b> Игроки проходят лобби, запускают игру, разыгрывают 3 полных хода и сжигают «Нечто» Огнемётом.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b>
     * Все переходы фаз синхронизируются через STOMP, карта защиты успешно сбрасывается в фазе 2,
     * при выбытии Нечто рассылается {@code GAME_OVER} с командой {@code HUMANS} и условием {@code THE_THING_ELIMINATED},
     * статус комнаты в БД становится {@code FINISHED}, а повторные ходы отклоняются в {@code /user/queue/errors}.
     * </p>
     */
    @Test
    @DisplayName("E2E полная партия: REST лобби -> STOMP старт -> паника и защита -> победа Людей (GAME_OVER)")
    void fullPartyE2E_LobbyToHumansVictory_OverRestAndStomp() throws Exception {
        String code = createRoomViaRest("101", "host1", "Хост 1", "E2E Партия 1", 6);
        joinRoomViaRest(code, "102", "p2", "Игрок 2");
        joinRoomViaRest(code, "103", "p3", "Игрок 3");
        JsonNode readyRoom = joinRoomViaRest(code, "104", "p4", "Игрок 4");
        assertThat(readyRoom.path("isReadyToStart").asBoolean()).isTrue();
        assertThat(readyRoom.path("currentPlayersCount").asInt()).isEqualTo(4);

        Map<String, StompSession> sessions = new LinkedHashMap<>();
        Map<String, BlockingQueue<String>> privateQueues = new LinkedHashMap<>();
        Map<String, BlockingQueue<String>> errorQueues = new LinkedHashMap<>();
        BlockingQueue<String> publicTopic = new LinkedBlockingQueue<>();

        for (String pid : List.of("101", "102", "103", "104")) {
            StompSession session = connectStomp(pid);
            sessions.put(pid, session);
            BlockingQueue<String> privQ = new LinkedBlockingQueue<>();
            BlockingQueue<String> errQ = new LinkedBlockingQueue<>();
            privateQueues.put(pid, privQ);
            errorQueues.put(pid, errQ);

            if ("101".equals(pid)) {
                subscribe(session, "/topic/room/" + code, publicTopic);
            }
            subscribe(session, "/user/queue/game", privQ);
            subscribe(session, "/user/queue/errors", errQ);
        }
        Thread.sleep(200);

        // Запуск партии по STOMP
        sessions.get("101").send("/app/room/" + code + "/start", "{\"telegramId\":\"101\"}");
        JsonNode startPub = pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                && "IN_PROGRESS".equals(root.path("status").asText()));
        assertThat(startPub.path("players")).hasSize(4);

        String thingId = null;
        for (String pid : List.of("101", "102", "103", "104")) {
            JsonNode priv = pollMatching(privateQueues.get(pid), root -> isEvent(root, "PLAYER_PRIVATE_STATE"));
            assertThat(priv.path("cards")).hasSize(4);
            if ("THE_THING".equals(priv.path("role").asText())) {
                thingId = pid;
            }
        }
        assertThat(thingId).isNotNull();

        ActiveGameState state = gameStartService.getActiveGame(code).orElseThrow();
        List<String> order = state.getSeatingOrder();
        String p0 = order.get(0);
        String p1 = order.get(1);

        // Гарантируем предсказуемую роль Нечто на позиции 3 (НЕ p0 и НЕ p1, но сосед для p2)
        String pos3 = order.get(3);
        if (!pos3.equals(thingId)) {
            swapPlayerRolesAndHands(state, thingId, pos3);
            thingId = pos3;
        }
        String killerNeighbor = order.get(2); // сосед для pos3 (thingId)

        // Ход 1 (p0): добор события -> сброс карты защиты -> обмен -> принятие обмена p1
        Card p0Defense = new Card(501, CardName.NO_THANKS, CardType.EVENT, 4, "Нет уж, спасибо!");
        Card p0Give = new Card(502, CardName.AXE, CardType.EVENT, 4, "Топор");
        Card p1Give = new Card(503, CardName.WHISKEY, CardType.EVENT, 4, "Виски");
        setTopDrawCard(state, new Card(504, CardName.SUSPICION, CardType.EVENT, 4, "Подозрение"));
        replaceHand(state, p0, List.of(p0Defense, p0Give,
                new Card(505, CardName.ANALYSIS, CardType.EVENT, 4, "Анализ"),
                new Card(506, CardName.LOOK_AROUND, CardType.EVENT, 4, "Гляди по сторонам")));
        replaceHand(state, p1, List.of(p1Give,
                new Card(507, CardName.NO_BARBECUE, CardType.EVENT, 4, "Никакого шашлыка!"),
                new Card(508, CardName.AXE, CardType.EVENT, 4, "Топор"),
                new Card(509, CardName.WHISKEY, CardType.EVENT, 4, "Виски")));

        publicTopic.clear();
        sessions.get(p0).send("/app/room/" + code + "/draw", "{\"telegramId\":\"" + p0 + "\"}");
        pollGameStatePhase(publicTopic, TurnPhase.PLAY_OR_DISCARD);

        // Проверка закрытого бага: карта защиты может быть сброшена в фазе PLAY_OR_DISCARD
        sessions.get(p0).send("/app/room/" + code + "/discard",
                "{\"telegramId\":\"" + p0 + "\",\"cardId\":501}");
        pollGameStatePhase(publicTopic, TurnPhase.END_TURN_EXCHANGE);

        sessions.get(p0).send("/app/room/" + code + "/exchange",
                "{\"telegramId\":\"" + p0 + "\",\"cardId\":502}");
        pollGameStatePhase(publicTopic, TurnPhase.AWAITING_DEFENSE);

        sessions.get(p1).send("/app/room/" + code + "/accept-exchange",
                "{\"telegramId\":\"" + p1 + "\",\"cardId\":503}");
        JsonNode afterTurn1 = pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                && TurnPhase.DRAW_CARD.name().equals(root.path("turnPhase").asText())
                && p1.equals(root.path("currentTurnPlayerId").asText()));
        assertThat(afterTurn1.path("currentTurnPlayerId").asText()).isEqualTo(p1);

        // Ход 2 (p1): добор паники OLD_ROPES -> обмен, отбитый защитой p2 картой NO_THANKS -> переход к killerNeighbor
        Card p1Offer = new Card(510, CardName.AXE, CardType.EVENT, 4, "Топор");
        Card p2NoThanks = new Card(511, CardName.NO_THANKS, CardType.EVENT, 4, "Нет уж, спасибо!");
        Card flamethrower = new Card(512, CardName.FLAMETHROWER, CardType.EVENT, 4, "Огнемёт");
        setTopDrawCard(state, new Card(89, CardName.OLD_ROPES, CardType.PANIC, 6, "Старые верёвки", "Паника"));
        replaceHand(state, p1, List.of(p1Offer,
                new Card(513, CardName.WHISKEY, CardType.EVENT, 4, "Виски"),
                new Card(514, CardName.ANALYSIS, CardType.EVENT, 4, "Анализ"),
                new Card(515, CardName.SUSPICION, CardType.EVENT, 4, "Подозрение")));
        replaceHand(state, killerNeighbor, List.of(p2NoThanks, flamethrower,
                new Card(516, CardName.AXE, CardType.EVENT, 4, "Топор"),
                new Card(517, CardName.WHISKEY, CardType.EVENT, 4, "Виски")));

        sessions.get(p1).send("/app/room/" + code + "/draw", "{\"telegramId\":\"" + p1 + "\"}");
        pollGameStatePhase(publicTopic, TurnPhase.END_TURN_EXCHANGE);

        sessions.get(p1).send("/app/room/" + code + "/exchange",
                "{\"telegramId\":\"" + p1 + "\",\"cardId\":510}");
        pollGameStatePhase(publicTopic, TurnPhase.AWAITING_DEFENSE);

        sessions.get(killerNeighbor).send("/app/room/" + code + "/defend",
                "{\"telegramId\":\"" + killerNeighbor + "\",\"cardId\":511}");
        pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                && TurnPhase.DRAW_CARD.name().equals(root.path("turnPhase").asText())
                && killerNeighbor.equals(root.path("currentTurnPlayerId").asText()));

        // Ход 3 (killerNeighbor): добор карты -> розыгрыш «Огнемёта» против Нечто -> Нечто принимает действие (/accept-action)
        setTopDrawCard(state, new Card(518, CardName.WHISKEY, CardType.EVENT, 4, "Виски"));
        sessions.get(killerNeighbor).send("/app/room/" + code + "/draw", "{\"telegramId\":\"" + killerNeighbor + "\"}");
        pollGameStatePhase(publicTopic, TurnPhase.PLAY_OR_DISCARD);

        sessions.get(killerNeighbor).send("/app/room/" + code + "/play",
                "{\"telegramId\":\"" + killerNeighbor + "\",\"cardId\":512,\"targetTelegramId\":\"" + thingId + "\"}");
        pollGameStatePhase(publicTopic, TurnPhase.AWAITING_DEFENSE);

        // Нечто подтверждает действие без ожидания 15с таймаута
        sessions.get(thingId).send("/app/room/" + code + "/accept-action",
                "{\"telegramId\":\"" + thingId + "\"}");

        JsonNode gameOver = pollMatching(publicTopic, root -> isEvent(root, "GAME_OVER"));
        assertThat(gameOver.path("winnerTeam").asText()).isEqualTo("HUMANS");
        assertThat(gameOver.path("victoryCondition").asText()).isEqualTo("THE_THING_ELIMINATED");
        assertThat(gameOver.path("revealedPlayers")).hasSize(4);
        assertThat(roomJpaRepository.findByCode(code).orElseThrow().getStatus()).isEqualTo(RoomStatus.FINISHED);

        // Попытка сделать ход после завершения партии отклоняется
        sessions.get(p0).send("/app/room/" + code + "/draw", "{\"telegramId\":\"" + p0 + "\"}");
        String errMsg = errorQueues.get(p0).poll(5, TimeUnit.SECONDS);
        assertThat(errMsg).isNotNull().contains("INVALID_GAME_ACTION");
    }

    /**
     * Проверяет сквозной E2E сценарий реконнекта в середине активной партии, выбытия по 4 инфекциям
     * и совместной победы «Нечто и Заражённых» ({@code THE_THING_AND_INFECTED}).
     *
     * <p><b>Предусловия (Given):</b> Партия на 4 игрока запущена через REST+STOMP.</p>
     *
     * <p><b>Действие (When):</b> Один игрок временно отключается и возвращается через {@code /reconnect};
     * один человек выбывает с 4 картами «Заражение!», а остальные живые люди заражаются в обмене от Нечто.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b>
     * Реконнект восстанавливает статус {@code ONLINE} и доставляет {@code PLAYER_PRIVATE_STATE};
     * при заражении последнего выжившего человека рассылается {@code GAME_OVER} с {@code THE_THING_AND_INFECTED}
     * и условием {@code ALL_SURVIVORS_INFECTED}.
     * </p>
     */
    @Test
    @DisplayName("E2E полная партия: 5-мин реконнект + выбытие 4 инфекций -> победа THE_THING_AND_INFECTED")
    void fullPartyE2E_ReconnectMidGameAndAllSurvivorsInfectedVictory() throws Exception {
        String code = createRoomViaRest("201", "h2", "Хост 2", "E2E Партия 2", 6);
        joinRoomViaRest(code, "202", "p2", "Игрок 2");
        joinRoomViaRest(code, "203", "p3", "Игрок 3");
        joinRoomViaRest(code, "204", "p4", "Игрок 4");

        StompSession hostSession = connectStomp("201");
        BlockingQueue<String> publicTopic = new LinkedBlockingQueue<>();
        subscribe(hostSession, "/topic/room/" + code, publicTopic);
        Thread.sleep(150);

        hostSession.send("/app/room/" + code + "/start", "{\"telegramId\":\"201\"}");
        pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE"));

        ActiveGameState state = gameStartService.getActiveGame(code).orElseThrow();
        List<String> order = state.getSeatingOrder();
        String thingId = order.stream().filter(id -> state.getRole(id) == PlayerRole.THE_THING).findFirst().orElseThrow();
        List<String> humans = order.stream().filter(id -> !id.equals(thingId)).toList();

        String reconnectingPlayer = humans.get(0);
        String fourInfVictim = humans.get(1);
        String alreadyInfectedTarget = humans.get(2);

        // Временное отключение и возврат по /reconnect
        roomService.updatePlayerConnectionStatus(code, reconnectingPlayer, ConnectionStatus.DISCONNECTED);
        assertThat(state.getConnectionStatus(reconnectingPlayer)).isEqualTo(ConnectionStatus.DISCONNECTED);

        StompSession reconnSession = connectStomp(reconnectingPlayer);
        BlockingQueue<String> reconnPrivQ = new LinkedBlockingQueue<>();
        subscribe(reconnSession, "/user/queue/game", reconnPrivQ);
        Thread.sleep(150);

        reconnSession.send("/app/room/" + code + "/reconnect", "{\"telegramId\":\"" + reconnectingPlayer + "\"}");
        JsonNode restoredPriv = pollMatching(reconnPrivQ, root -> isEvent(root, "PLAYER_PRIVATE_STATE"));
        assertThat(restoredPriv.path("telegramId").asText()).isEqualTo(reconnectingPlayer);
        assertThat(state.getConnectionStatus(reconnectingPlayer)).isEqualTo(ConnectionStatus.ONLINE);

        // Выбытие fourInfVictim из-за 4 карт Заражения (добирает 4-ю инфекцию и сбрасывает не-инфекцию)
        state.setCurrentTurnIndex(order.indexOf(fourInfVictim));
        state.setTurnPhase(TurnPhase.DRAW_CARD);
        replaceHand(state, fourInfVictim, List.of(
                new Card(601, CardName.INFECTION, CardType.EVENT, 4, "Заражение!"),
                new Card(602, CardName.INFECTION, CardType.EVENT, 4, "Заражение!"),
                new Card(603, CardName.INFECTION, CardType.EVENT, 4, "Заражение!"),
                new Card(604, CardName.AXE, CardType.EVENT, 4, "Топор")));
        setTopDrawCard(state, new Card(605, CardName.INFECTION, CardType.EVENT, 4, "Заражение!"));

        gameTurnService.drawCard(code, fourInfVictim);
        gameTurnService.discardCard(code, fourInfVictim, 604);
        assertThat(state.isAlive(fourInfVictim)).isFalse();

        // Роль alreadyInfectedTarget меняем на INFECTED, а последнего живого reconnectingPlayer заражает Нечто
        state.setRole(alreadyInfectedTarget, PlayerRole.INFECTED);
        state.setCurrentTurnIndex(order.indexOf(thingId));
        state.setTurnPhase(TurnPhase.END_TURN_EXCHANGE);

        Card infToPass = new Card(606, CardName.INFECTION, CardType.EVENT, 4, "Заражение!");
        Card cardBack = new Card(607, CardName.WHISKEY, CardType.EVENT, 4, "Виски");
        replaceHand(state, thingId, List.of(new Card(1, CardName.THE_THING, CardType.EVENT, 4, "Нечто"), infToPass));
        replaceHand(state, reconnectingPlayer, List.of(cardBack));

        // Гарантируем, что thingId и reconnectingPlayer являются соседями по ходу игры
        int thingPos = state.getPosition(thingId);
        int nextPos = state.findNextPlayerIndexAfter(thingId);
        String nextId = state.getSeatingOrder().get(nextPos);
        if (!nextId.equals(reconnectingPlayer)) {
            state.swapSeats(nextId, reconnectingPlayer);
            state.setCurrentTurnIndex(thingPos);
        }

        publicTopic.clear();
        StompSession thingSession = connectStomp(thingId);
        Thread.sleep(100);
        thingSession.send("/app/room/" + code + "/exchange",
                "{\"telegramId\":\"" + thingId + "\",\"cardId\":606}");
        pollGameStatePhase(publicTopic, TurnPhase.AWAITING_DEFENSE);

        reconnSession.send("/app/room/" + code + "/accept-exchange",
                "{\"telegramId\":\"" + reconnectingPlayer + "\",\"cardId\":607}");

        JsonNode gameOver = pollMatching(publicTopic, root -> isEvent(root, "GAME_OVER"));
        assertThat(gameOver.path("winnerTeam").asText()).isEqualTo("THE_THING_AND_INFECTED");
        assertThat(gameOver.path("victoryCondition").asText()).isEqualTo("ALL_SURVIVORS_INFECTED");
        assertThat(roomJpaRepository.findByCode(code).orElseThrow().getStatus()).isEqualTo(RoomStatus.FINISHED);
    }

    /**
     * Проверяет сквозной E2E сценарий единоличной победы «Нечто» ({@code THE_THING_LAST_SURVIVOR}):
     * все остальные участники последовательно выбывают (Огнемёт, 4 инфекции и 5-минутный таймаут реконнекта).
     *
     * <p><b>Предусловия (Given):</b> Запущена партия на 4 игрока.</p>
     *
     * <p><b>Действие (When):</b> Нечто сжигает первого человека Огнемётом, второй выбывает от 4 инфекций,
     * третий не возвращается в течение 5 минут после дисконнекта.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b>
     * Рассылается событие {@code GAME_OVER} с командой {@code THE_THING}, условием {@code THE_THING_LAST_SURVIVOR},
     * единственным победителем {@code thingId}, а статус в БД меняется на {@code FINISHED}.
     * </p>
     */
    @Test
    @DisplayName("E2E полная партия: Нечто остаётся единственным выжившим -> победа THE_THING")
    void fullPartyE2E_ThingLastSurvivorSoloVictory() throws Exception {
        String code = createRoomViaRest("301", "h3", "Хост 3", "E2E Партия 3", 6);
        joinRoomViaRest(code, "302", "p2", "Игрок 2");
        joinRoomViaRest(code, "303", "p3", "Игрок 3");
        joinRoomViaRest(code, "304", "p4", "Игрок 4");

        StompSession hostSession = connectStomp("301");
        BlockingQueue<String> publicTopic = new LinkedBlockingQueue<>();
        subscribe(hostSession, "/topic/room/" + code, publicTopic);
        Thread.sleep(150);

        hostSession.send("/app/room/" + code + "/start", "{\"telegramId\":\"301\"}");
        pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE"));

        ActiveGameState state = gameStartService.getActiveGame(code).orElseThrow();
        List<String> order = state.getSeatingOrder();
        String thingId = order.stream().filter(id -> state.getRole(id) == PlayerRole.THE_THING).findFirst().orElseThrow();
        List<String> humans = order.stream().filter(id -> !id.equals(thingId)).toList();
        String v1 = humans.get(0);
        String v2 = humans.get(1);
        String v3 = humans.get(2);

        // 1. Выбытие v1 от Огнемёта
        int thingPos = state.getPosition(thingId);
        int neighborPos = Math.floorMod(thingPos + 1, order.size());
        String neighbor = order.get(neighborPos);
        if (!neighbor.equals(v1)) {
            state.swapSeats(neighbor, v1);
        }
        state.setCurrentTurnIndex(state.getPosition(thingId));
        state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);
        replaceHand(state, thingId, List.of(
                new Card(1, CardName.THE_THING, CardType.EVENT, 4, "Нечто"),
                new Card(701, CardName.FLAMETHROWER, CardType.EVENT, 4, "Огнемёт")));
        gameTurnService.playCard(code, thingId, 701, v1, null);
        gameTurnService.acceptAction(code, v1);
        assertThat(state.isAlive(v1)).isFalse();

        // 2. Выбытие v2 от 4 карт Заражения
        state.setCurrentTurnIndex(state.getPosition(v2));
        state.setTurnPhase(TurnPhase.DRAW_CARD);
        replaceHand(state, v2, List.of(
                new Card(702, CardName.INFECTION, CardType.EVENT, 4, "Заражение!"),
                new Card(703, CardName.INFECTION, CardType.EVENT, 4, "Заражение!"),
                new Card(704, CardName.INFECTION, CardType.EVENT, 4, "Заражение!"),
                new Card(705, CardName.AXE, CardType.EVENT, 4, "Топор")));
        setTopDrawCard(state, new Card(706, CardName.INFECTION, CardType.EVENT, 4, "Заражение!"));
        gameTurnService.drawCard(code, v2);
        gameTurnService.discardCard(code, v2, 705);
        assertThat(state.isAlive(v2)).isFalse();

        // 3. Выбытие последнего человека v3 по 5-минутному таймауту реконнекта
        publicTopic.clear();
        state.markDisconnected(v3, Instant.now().minus(Duration.ofMinutes(6)));
        gameTurnService.checkAndProcessReconnectTimeouts(code, Duration.ofMinutes(5), Instant.now());

        JsonNode gameOver = pollMatching(publicTopic, root -> isEvent(root, "GAME_OVER"));
        assertThat(gameOver.path("winnerTeam").asText()).isEqualTo("THE_THING");
        assertThat(gameOver.path("victoryCondition").asText()).isEqualTo("THE_THING_LAST_SURVIVOR");
        assertThat(gameOver.path("winnerPlayerIds")).hasSize(1);
        assertThat(gameOver.path("winnerPlayerIds").get(0).asText()).isEqualTo(thingId);
        assertThat(roomJpaRepository.findByCode(code).orElseThrow().getStatus()).isEqualTo(RoomStatus.FINISHED);
    }

    private String createRoomViaRest(String tgId, String username, String displayName, String name, int maxPlayers) throws Exception {
        String body = """
                {
                  "telegramId": "%s",
                  "username": "%s",
                  "displayName": "%s",
                  "name": "%s",
                  "maxPlayers": %d
                }
                """.formatted(tgId, username, displayName, name, maxPlayers);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/rooms"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isIn(200, 201);
        return objectMapper.readTree(resp.body()).path("code").asText();
    }

    private JsonNode joinRoomViaRest(String code, String tgId, String username, String displayName) throws Exception {
        String body = """
                {
                  "telegramId": "%s",
                  "username": "%s",
                  "displayName": "%s"
                }
                """.formatted(tgId, username, displayName);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/rooms/" + code + "/join"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        return objectMapper.readTree(resp.body());
    }

    private StompSession connectStomp(String telegramId) throws Exception {
        StompHeaders headers = new StompHeaders();
        headers.add("telegramId", telegramId);
        StompSession session = stompClient.connectAsync(
                "ws://localhost:" + port + "/ws-game",
                new WebSocketHttpHeaders(),
                headers,
                new StompSessionHandlerAdapter() {}
        ).get(5, TimeUnit.SECONDS);
        openSessions.add(session);
        return session;
    }

    private void subscribe(StompSession session, String destination, BlockingQueue<String> targetQueue) {
        session.subscribe(destination, new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return String.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                targetQueue.offer((String) payload);
            }
        });
    }

    private JsonNode pollGameStatePhase(BlockingQueue<String> queue, TurnPhase expectedPhase) throws Exception {
        return pollMatching(queue, root -> isEvent(root, "GAME_STATE")
                && expectedPhase.name().equals(root.path("turnPhase").asText()));
    }

    private JsonNode pollMatching(BlockingQueue<String> queue, Predicate<JsonNode> predicate) throws Exception {
        long deadline = System.currentTimeMillis() + 7000;
        while (System.currentTimeMillis() < deadline) {
            String msg = queue.poll(500, TimeUnit.MILLISECONDS);
            if (msg != null) {
                JsonNode root = objectMapper.readTree(msg);
                if (predicate.test(root)) {
                    return root;
                }
            }
        }
        throw new AssertionError("Did not receive matching STOMP message within timeout");
    }

    private boolean isEvent(JsonNode root, String name) {
        return name.equals(root.path("event").asText()) || name.equals(root.path("type").asText());
    }

    @SuppressWarnings("unchecked")
    private void replaceHand(ActiveGameState state, String playerId, List<Card> cards) throws Exception {
        Field handsField = ActiveGameState.class.getDeclaredField("hands");
        handsField.setAccessible(true);
        Map<String, List<Card>> hands = (Map<String, List<Card>>) handsField.get(state);
        List<Card> hand = hands.get(playerId);
        hand.clear();
        hand.addAll(cards);
    }

    @SuppressWarnings("unchecked")
    private void setTopDrawCard(ActiveGameState state, Card card) throws Exception {
        Field drawField = ActiveGameState.class.getDeclaredField("drawPile");
        drawField.setAccessible(true);
        List<Card> drawPile = (List<Card>) drawField.get(state);
        drawPile.add(0, card);
    }

    private void swapPlayerRolesAndHands(ActiveGameState state, String pA, String pB) throws Exception {
        PlayerRole roleA = state.getRole(pA);
        PlayerRole roleB = state.getRole(pB);
        List<Card> handA = new ArrayList<>(state.getHand(pA));
        List<Card> handB = new ArrayList<>(state.getHand(pB));
        state.setRole(pA, roleB);
        state.setRole(pB, roleA);
        replaceHand(state, pA, handB);
        replaceHand(state, pB, handA);
    }
}
