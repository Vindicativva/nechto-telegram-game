package ru.nechto.websocket;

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
import ru.nechto.dto.game.GameStartResult;
import ru.nechto.dto.request.CreateRoomRequest;
import ru.nechto.dto.response.RoomResponse;
import ru.nechto.model.Card;
import ru.nechto.model.CardName;
import ru.nechto.model.CardType;
import ru.nechto.model.ConnectionStatus;
import ru.nechto.model.PlayerRole;
import ru.nechto.model.RoomStatus;
import ru.nechto.model.TelegramUser;
import ru.nechto.model.TurnPhase;
import ru.nechto.repository.jpa.RoomJpaRepository;
import ru.nechto.repository.jpa.RoomParticipantJpaRepository;
import ru.nechto.service.GameStartService;
import ru.nechto.service.GameTurnService;
import ru.nechto.service.RoomService;

import java.lang.reflect.Type;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Интеграционные тесты STOMP (/ws-game) для карт паники ({@code /app/room/{code}/resolve-panic}),
 * 5-минутного реконнекта в активной партии ({@code /app/room/{code}/reconnect})
 * и рассылки события завершения игры {@code GAME_OVER}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class GamePanicVictoryReconnectStompIntegrationTest {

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

    private WebSocketStompClient stompClient;
    private StompSession sessionHost;
    private StompSession sessionPlayer;

    @BeforeEach
    void setUp() {
        participantJpaRepository.deleteAll();
        roomJpaRepository.deleteAll();

        stompClient = new WebSocketStompClient(new StandardWebSocketClient());
        stompClient.setMessageConverter(new StringMessageConverter());
    }

    @AfterEach
    void tearDown() {
        if (sessionHost != null && sessionHost.isConnected()) {
            sessionHost.disconnect();
        }
        if (sessionPlayer != null && sessionPlayer.isConnected()) {
            sessionPlayer.disconnect();
        }
        if (stompClient != null) {
            stompClient.stop();
        }
    }

    private StompSession connectStompWithUser(String telegramId) throws Exception {
        String url = "ws://localhost:" + port + "/ws-game";
        StompHeaders connectHeaders = new StompHeaders();
        connectHeaders.add("telegramId", telegramId);
        return stompClient.connectAsync(url, new WebSocketHttpHeaders(), connectHeaders, new StompSessionHandlerAdapter() {})
                .get(5, TimeUnit.SECONDS);
    }

    private JsonNode pollEvent(BlockingQueue<String> messages, String targetEvent) throws Exception {
        long deadline = System.currentTimeMillis() + 7000;
        while (System.currentTimeMillis() < deadline) {
            String msg = messages.poll(1, TimeUnit.SECONDS);
            if (msg != null) {
                JsonNode root = objectMapper.readTree(msg);
                String event = root.path("event").asText();
                String type = root.path("type").asText();
                if (targetEvent.equals(event) || targetEvent.equals(type)) {
                    return root;
                }
            }
        }
        throw new AssertionError("Did not receive event '" + targetEvent + "' within timeout");
    }

    /**
     * Проверяет сквозное разрешение интерактивной карты паники через STOMP ({@code /app/room/{code}/resolve-panic}).
     *
     * <p><b>Предусловия (Given):</b> В комнате 4 игрока, партия запущена. Первый игрок подключён к STOMP
     * и вытягивает карту паники {@code GET_OUT}, переводящую партию в фазу {@code AWAITING_PANIC}.</p>
     *
     * <p><b>Действие (When):</b> Активный игрок отправляет команду {@code /app/room/{code}/resolve-panic} с выбором цели.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b> В топик комнаты приходит {@code GAME_STATE} с фазой {@code END_TURN_EXCHANGE},
     * а позиции игроков за столом поменялись местами.
     * </p>
     */
    @Test
    @DisplayName("STOMP /resolve-panic: разрешение карты паники «Убирайся прочь!»")
    void resolvePanic_ViaStomp_SwapsSeatsAndTransitionsToEndTurnExchange() throws Exception {
        RoomResponse room = roomService.createRoom(TelegramUser.of("9001", "h9", "Хост 9"),
                new CreateRoomRequest("Паника STOMP", 6));
        roomService.joinRoom(room.code(), TelegramUser.of("9002", "p2", "Игрок 2"));
        roomService.joinRoom(room.code(), TelegramUser.of("9003", "p3", "Игрок 3"));
        roomService.joinRoom(room.code(), TelegramUser.of("9004", "p4", "Игрок 4"));

        GameStartResult startResult = gameStartService.startGame(room.code(), "9001");
        ActiveGameState state = startResult.activeGameState();
        String firstPlayer = state.getCurrentTurnPlayerId();
        String targetPlayer = state.getSeatingOrder().get(2);

        // Помещаем GET_OUT в начало колоды через синхронизированный вызов состояния
        state.addToDrawPile(List.of()); // проверяем доступ к состоянию
        java.lang.reflect.Field drawPileField = ActiveGameState.class.getDeclaredField("drawPile");
        drawPileField.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<Card> drawPile = (List<Card>) drawPileField.get(state);
        drawPile.add(0, new Card(97, CardName.GET_OUT, CardType.PANIC, 4, "Убирайся прочь!", "Паника"));

        sessionHost = connectStompWithUser(firstPlayer);
        BlockingQueue<String> topicMessages = new LinkedBlockingQueue<>();
        sessionHost.subscribe("/topic/room/" + room.code(), new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) { return String.class; }
            @Override
            public void handleFrame(StompHeaders headers, Object payload) { topicMessages.offer((String) payload); }
        });

        sessionHost.send("/app/room/" + room.code() + "/draw",
                "{\"telegramId\":\"" + firstPlayer + "\"}");
        JsonNode awaitingState = pollEvent(topicMessages, "GAME_STATE");
        assertThat(awaitingState.path("turnPhase").asText()).isEqualTo(TurnPhase.AWAITING_PANIC.name());

        String resolvePayload = """
                {
                    "telegramId": "%s",
                    "targetTelegramId": "%s"
                }
                """.formatted(firstPlayer, targetPlayer);
        sessionHost.send("/app/room/" + room.code() + "/resolve-panic", resolvePayload);

        JsonNode updatedState = pollEvent(topicMessages, "GAME_STATE");
        assertThat(updatedState.path("turnPhase").asText()).isEqualTo(TurnPhase.END_TURN_EXCHANGE.name());
        assertThat(state.getPosition(firstPlayer)).isEqualTo(2);
        assertThat(state.getPosition(targetPlayer)).isEqualTo(0);
    }

    /**
     * Проверяет 5-минутный реконнект через STOMP ({@code /app/room/{code}/reconnect}) и завершение
     * партии событием {@code GAME_OVER} при выбытии «Нечто» по таймауту.
     *
     * <p><b>Предусловия (Given):</b> В активной партии на 4 игрока участник {@code 9102} отключился,
     * а затем вернулся по команде {@code /app/room/{code}/reconnect}.</p>
     *
     * <p><b>Действие (When):</b> После реконнекта {@code 9102} отключается игрок {@code THE_THING}
     * и срабатывает проверка 5-минутного таймаута.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b>
     * <ul>
     *     <li>Реконнект возвращает статус {@code ONLINE} для {@code 9102} и доставляет {@code PLAYER_PRIVATE_STATE} с его ролью и 4 картами в {@code /user/queue/game};</li>
     *     <li>Истечение 5 минут для {@code THE_THING} рассылает в топик событие {@code GAME_OVER} с командой {@code HUMANS} и переводит комнату в БД в {@code FINISHED}.</li>
     * </ul>
     * </p>
     */
    @Test
    @DisplayName("STOMP /reconnect и событие GAME_OVER при таймауте Нечто")
    void reconnectAndGameOver_ViaStomp_RestoresStateAndBroadcastsVictory() throws Exception {
        RoomResponse room = roomService.createRoom(TelegramUser.of("9101", "h91", "Хост 91"),
                new CreateRoomRequest("Реконнект и Победа", 6));
        roomService.joinRoom(room.code(), TelegramUser.of("9102", "p912", "Игрок 2"));
        roomService.joinRoom(room.code(), TelegramUser.of("9103", "p913", "Игрок 3"));
        roomService.joinRoom(room.code(), TelegramUser.of("9104", "p914", "Игрок 4"));

        GameStartResult startResult = gameStartService.startGame(room.code(), "9101");
        ActiveGameState state = startResult.activeGameState();

        // Отключаем игрока 9102
        roomService.updatePlayerConnectionStatus(room.code(), "9102", ConnectionStatus.DISCONNECTED);
        assertThat(state.getConnectionStatus("9102")).isEqualTo(ConnectionStatus.DISCONNECTED);

        sessionPlayer = connectStompWithUser("9102");
        BlockingQueue<String> topicMessages = new LinkedBlockingQueue<>();
        BlockingQueue<String> privateMessages = new LinkedBlockingQueue<>();

        sessionPlayer.subscribe("/topic/room/" + room.code(), new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) { return String.class; }
            @Override
            public void handleFrame(StompHeaders headers, Object payload) { topicMessages.offer((String) payload); }
        });
        sessionPlayer.subscribe("/user/queue/game", new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) { return String.class; }
            @Override
            public void handleFrame(StompHeaders headers, Object payload) { privateMessages.offer((String) payload); }
        });

        sessionPlayer.send("/app/room/" + room.code() + "/reconnect", "{\"telegramId\":\"9102\"}");

        JsonNode priv = pollEvent(privateMessages, "PLAYER_PRIVATE_STATE");
        assertThat(priv.path("telegramId").asText()).isEqualTo("9102");
        assertThat(priv.path("cards").size()).isEqualTo(4);
        assertThat(state.getConnectionStatus("9102")).isEqualTo(ConnectionStatus.ONLINE);

        // Находим Нечто и имитируем 5-минутное истечение таймаута
        String thingId = state.getRoles().entrySet().stream()
                .filter(e -> e.getValue() == PlayerRole.THE_THING)
                .map(java.util.Map.Entry::getKey)
                .findFirst()
                .orElseThrow();

        Instant disconnectTime = Instant.now().minus(Duration.ofMinutes(6));
        state.markDisconnected(thingId, disconnectTime);
        gameTurnService.checkAndProcessReconnectTimeouts(room.code(), Duration.ofMinutes(5), Instant.now());

        JsonNode gameOver = pollEvent(topicMessages, "GAME_OVER");
        assertThat(gameOver.path("winnerTeam").asText()).isEqualTo("HUMANS");
        assertThat(gameOver.path("victoryCondition").asText()).isEqualTo("THE_THING_ELIMINATED");
        assertThat(gameOver.path("revealedPlayers").size()).isEqualTo(4);
        assertThat(roomJpaRepository.findByCode(room.code()).orElseThrow().getStatus()).isEqualTo(RoomStatus.FINISHED);
    }
}
