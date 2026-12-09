package ru.nechto.security;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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
import ru.nechto.dto.request.CreateRoomRequest;
import ru.nechto.dto.response.RoomResponse;
import ru.nechto.model.Card;
import ru.nechto.model.CardName;
import ru.nechto.model.CardType;
import ru.nechto.model.PlayerRole;
import ru.nechto.model.TelegramUser;
import ru.nechto.model.TurnPhase;
import ru.nechto.repository.jpa.RoomJpaRepository;
import ru.nechto.repository.jpa.RoomParticipantJpaRepository;
import ru.nechto.service.GameStartService;
import ru.nechto.service.RoomService;

import java.lang.reflect.Field;
import java.lang.reflect.Type;
import java.util.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Аудит безопасности и принципа Zero Trust (п. 4.1.5, п. 4.2.11, п. 4.5.1 ТЗ):
 * проверка полного отсутствия утечек скрытых ролей и закрытых карт игроков
 * в публичных WebSocket-топиках, в очередях других игроков и в серверных логах.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class DataSecurityAndZeroTrustAuditTest {

    @LocalServerPort
    private int port;

    @Autowired
    private RoomService roomService;

    @Autowired
    private GameStartService gameStartService;

    @Autowired
    private RoomJpaRepository roomJpaRepository;

    @Autowired
    private RoomParticipantJpaRepository participantJpaRepository;

    @Autowired
    private ObjectMapper objectMapper;

    private WebSocketStompClient stompClient;
    private final List<StompSession> openSessions = new ArrayList<>();
    private ListAppender<ILoggingEvent> logAppender;
    private Logger nechtoLogger;

    @BeforeEach
    void setUp() {
        participantJpaRepository.deleteAll();
        roomJpaRepository.deleteAll();
        stompClient = new WebSocketStompClient(new StandardWebSocketClient());
        stompClient.setMessageConverter(new StringMessageConverter());

        nechtoLogger = (Logger) LoggerFactory.getLogger("ru.nechto");
        logAppender = new ListAppender<>();
        logAppender.start();
        nechtoLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        if (nechtoLogger != null && logAppender != null) {
            nechtoLogger.detachAppender(logAppender);
            logAppender.stop();
        }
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
     * Проверяет отсутствие утечек ролей и закрытых карт в публичных WebSocket-сообщениях
     * и серверных логах на протяжении старта партии, приватных осмотров («Анализ», «Подозрение»,
     * «Только между нами…», «Страх») и скрытого заражения в обмене (п. 4.1.5 ТЗ).
     *
     * <p><b>Предусловия (Given):</b> Комната на 4 игрока, все подключены к STOMP и к логеру прикреплён {@code ListAppender}.</p>
     *
     * <p><b>Действие (When):</b> Запускается партия, выполняются добор, розыгрыш {@code ANALYSIS},
     * паника {@code JUST_BETWEEN_US}, защита {@code FEAR} и тайное заражение человека от Нечто в обмене.</p>
     *
     * <p><b>Ожидаемый результат (Then):</b>
     * <ul>
     *     <li>Ни одно сообщение в {@code /topic/room/{code}} не содержит {@code role}, {@code THE_THING}, {@code INFECTED}, {@code HUMAN}, массива карт или скрытых названий карт;</li>
     *     <li>Каждая очередь {@code /user/queue/game} содержит приватное состояние только своего владельца;</li>
     *     <li>Ни одно событие серверного лога в пакетe {@code ru.nechto} не содержит идентификаторов ролей ({@code theThingPlayer}, {@code THE_THING}, {@code INFECTED}) или списков карт.</li>
     * </ul>
     * </p>
     */
    @Test
    @DisplayName("Аудит Zero Trust: отсутствие утечек ролей/карт в публичных WS-топиках и логах")
    void zeroTrustAudit_NoRolesOrCardsLeakedInPublicWsTopicsOrServerLogs() throws Exception {
        RoomResponse room = roomService.createRoom(TelegramUser.of("5001", "u1", "Игрок 1"),
                new CreateRoomRequest("ZeroTrust Аудит", 6));
        String code = room.code();
        roomService.joinRoom(code, TelegramUser.of("5002", "u2", "Игрок 2"));
        roomService.joinRoom(code, TelegramUser.of("5003", "u3", "Игрок 3"));
        roomService.joinRoom(code, TelegramUser.of("5004", "u4", "Игрок 4"));

        BlockingQueue<String> publicTopic = new LinkedBlockingQueue<>();
        Map<String, BlockingQueue<String>> privateQueues = new LinkedHashMap<>();
        Map<String, StompSession> sessions = new LinkedHashMap<>();

        for (String pid : List.of("5001", "5002", "5003", "5004")) {
            StompSession s = connectStomp(pid);
            sessions.put(pid, s);
            BlockingQueue<String> q = new LinkedBlockingQueue<>();
            privateQueues.put(pid, q);
            if ("5001".equals(pid)) {
                subscribe(s, "/topic/room/" + code, publicTopic);
            }
            subscribe(s, "/user/queue/game", q);
        }
        Thread.sleep(200);

        // Очищаем логи лобби до старта активной партии
        logAppender.list.clear();

        sessions.get("5001").send("/app/room/" + code + "/start", "{\"telegramId\":\"5001\"}");
        pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE"));
        for (String pid : List.of("5001", "5002", "5003", "5004")) {
            pollMatching(privateQueues.get(pid), root -> isEvent(root, "PLAYER_PRIVATE_STATE"));
        }

        ActiveGameState state = gameStartService.getActiveGame(code).orElseThrow();
        List<String> order = state.getSeatingOrder();
        String thingId = order.stream().filter(id -> state.getRole(id) == PlayerRole.THE_THING).findFirst().orElseThrow();
        String neighborHuman = state.getLivingNeighborInDirection(thingId, 1, 1);

        // Подготавливаем руку Нечто: Обычное событие + Анализ + Заражение, и руку соседа: Страх + Виски
        replaceHand(state, thingId, List.of(
                new Card(1, CardName.THE_THING, CardType.EVENT, 4, "Нечто"),
                new Card(801, CardName.ANALYSIS, CardType.EVENT, 4, "Анализ"),
                new Card(802, CardName.INFECTION, CardType.EVENT, 4, "Заражение!"),
                new Card(803, CardName.AXE, CardType.EVENT, 4, "Топор")));
        replaceHand(state, neighborHuman, List.of(
                new Card(804, CardName.FEAR, CardType.EVENT, 4, "Страх"),
                new Card(805, CardName.WHISKEY, CardType.EVENT, 4, "Виски"),
                new Card(806, CardName.AXE, CardType.EVENT, 4, "Топор"),
                new Card(807, CardName.SUSPICION, CardType.EVENT, 4, "Подозрение")));

        // Начинаем ход Нечто: добор -> Анализ -> обмен с ответом Fear
        state.setCurrentTurnIndex(state.getPosition(thingId));
        state.setTurnPhase(TurnPhase.DRAW_CARD);
        setTopDrawCard(state, new Card(808, CardName.AXE, CardType.EVENT, 4, "Топор"));

        sessions.get(thingId).send("/app/room/" + code + "/draw", "{\"telegramId\":\"" + thingId + "\"}");
        pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                && TurnPhase.PLAY_OR_DISCARD.name().equals(root.path("turnPhase").asText()));

        // Розыгрыш Анализ (приватное раскрытие строго thingId)
        sessions.get(thingId).send("/app/room/" + code + "/play",
                "{\"telegramId\":\"" + thingId + "\",\"cardId\":801,\"targetTelegramId\":\"" + neighborHuman + "\"}");
        JsonNode analysisPriv = pollMatching(privateQueues.get(thingId), root -> isEvent(root, "GAME_ACTION"));
        assertThat(analysisPriv.path("cards")).hasSize(4);

        // Обмен с предложением Заражения, отражённый картой Страх (FEAR) -> показ только neighborHuman
        setTopDrawCard(state, new Card(809, CardName.AXE, CardType.EVENT, 4, "Топор"));
        sessions.get(thingId).send("/app/room/" + code + "/exchange",
                "{\"telegramId\":\"" + thingId + "\",\"cardId\":802}");
        pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                && TurnPhase.AWAITING_DEFENSE.name().equals(root.path("turnPhase").asText()));

        sessions.get(neighborHuman).send("/app/room/" + code + "/defend",
                "{\"telegramId\":\"" + neighborHuman + "\",\"cardId\":804}");
        JsonNode fearPriv = pollMatching(privateQueues.get(neighborHuman), root -> isEvent(root, "GAME_ACTION"));
        assertThat(fearPriv.path("cards")).hasSize(1);

        // Интерактивная паника JUST_BETWEEN_US — показ карт строго выбранному соседу
        state.setCurrentTurnIndex(state.getPosition(thingId));
        state.setTurnPhase(TurnPhase.DRAW_CARD);
        setTopDrawCard(state, new Card(106, CardName.JUST_BETWEEN_US, CardType.PANIC, 7, "Только между нами…", "Паника"));
        sessions.get(thingId).send("/app/room/" + code + "/draw", "{\"telegramId\":\"" + thingId + "\"}");
        pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                && TurnPhase.AWAITING_PANIC.name().equals(root.path("turnPhase").asText()));

        sessions.get(thingId).send("/app/room/" + code + "/resolve-panic",
                "{\"telegramId\":\"" + thingId + "\",\"targetTelegramId\":\"" + neighborHuman + "\"}");
        JsonNode jbuPriv = pollMatching(privateQueues.get(neighborHuman),
                root -> isEvent(root, "GAME_ACTION") && root.path("message").asText().contains("Только между нами"));
        assertThat(jbuPriv.path("cards").size()).isGreaterThan(0);

        // 1. Аудит всех публичных сообщений в /topic/room/{code}
        List<String> allPublicMessages = new ArrayList<>();
        publicTopic.drainTo(allPublicMessages);
        assertThat(allPublicMessages).isNotEmpty();

        for (String msg : allPublicMessages) {
            JsonNode root = objectMapper.readTree(msg);
            assertThat(msg).doesNotContain("\"role\"");
            assertThat(msg).doesNotContain("THE_THING");
            assertThat(msg).doesNotContain("INFECTED");
            assertThat(msg).doesNotContain("\"HUMAN\"");
            if (isEvent(root, "GAME_STATE")) {
                assertThat(msg).doesNotContain("\"cards\":");
                for (JsonNode p : root.path("players")) {
                    assertThat(p.has("role")).isFalse();
                    assertThat(p.has("cards")).isFalse();
                    assertThat(p.has("hand")).isFalse();
                }
            }
            if (isEvent(root, "GAME_ACTION")) {
                assertThat(root.path("cards").size()).isZero();
            }
        }

        // 2. Аудит приватных очередей: никто не получил чужой PLAYER_PRIVATE_STATE и лишний GAME_ACTION
        List<String> bystanders = order.stream()
                .filter(id -> !id.equals(thingId) && !id.equals(neighborHuman))
                .toList();
        for (String bystander : bystanders) {
            List<String> msgs = new ArrayList<>();
            privateQueues.get(bystander).drainTo(msgs);
            for (String m : msgs) {
                JsonNode root = objectMapper.readTree(m);
                assertThat(isEvent(root, "GAME_ACTION")).isFalse();
                if (isEvent(root, "PLAYER_PRIVATE_STATE")) {
                    assertThat(root.path("telegramId").asText()).isEqualTo(bystander);
                }
            }
        }

        // 3. Аудит серверных логов (п. 4.1.5 ТЗ)
        List<String> loggedMessages = logAppender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
        assertThat(loggedMessages).isNotEmpty();
        for (String logLine : loggedMessages) {
            assertThat(logLine).doesNotContain("theThingPlayer");
            assertThat(logLine).doesNotContain("THE_THING");
            assertThat(logLine).doesNotContain("INFECTED");
            assertThat(logLine).doesNotContain("HUMAN");
            assertThat(logLine).doesNotContain("«Нечто»");
        }
    }

    /**
     * Проверяет, что игровые ошибки (например, попытка сбросить карту «Нечто») отправляются
     * строго в личную очередь отправителя ({@code /user/queue/errors}), не транслируются
     * в общий топик ошибок комнаты и не раскрывают секретные детали в логах.
     *
     * <p><b>Предусловия (Given):</b> В активной партии игрок-Нечто и обычный игрок подписаны на {@code /topic/room/{code}/errors}
     * и личные {@code /user/queue/errors}.</p>
     *
     * <p><b>Действие (When):</b> Нечто в фазу 2 пытается сбросить карту №1 («Нечто»).</p>
     *
     * <p><b>Ожидаемый результат (Then):</b>
     * Отправитель получает {@code INVALID_GAME_ACTION} в {@code /user/queue/errors};
     * общий топик ошибок и личная очередь другого игрока остаются пустыми;
     * серверный лог содержит только код ошибки без текста про «Нечто».
     * </p>
     */
    @Test
    @DisplayName("Аудит Zero Trust: игровые ошибки (INVALID_GAME_ACTION) не утекают в топик и логи")
    void zeroTrustAudit_IllegalGameActionErrorsStayStrictlyPrivateAndDoNotLeakInLogs() throws Exception {
        RoomResponse room = roomService.createRoom(TelegramUser.of("5101", "u1", "Игрок 1"),
                new CreateRoomRequest("Приватные ошибки", 6));
        String code = room.code();
        roomService.joinRoom(code, TelegramUser.of("5102", "u2", "Игрок 2"));
        roomService.joinRoom(code, TelegramUser.of("5103", "u3", "Игрок 3"));
        roomService.joinRoom(code, TelegramUser.of("5104", "u4", "Игрок 4"));

        gameStartService.startGame(code, "5101");
        ActiveGameState state = gameStartService.getActiveGame(code).orElseThrow();
        String thingId = state.getRoles().entrySet().stream()
                .filter(e -> e.getValue() == PlayerRole.THE_THING)
                .map(Map.Entry::getKey)
                .findFirst()
                .orElseThrow();
        String humanId = state.getSeatingOrder().stream()
                .filter(id -> !id.equals(thingId))
                .findFirst()
                .orElseThrow();

        state.setCurrentTurnIndex(state.getPosition(thingId));
        state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);

        StompSession thingSession = connectStomp(thingId);
        StompSession humanSession = connectStomp(humanId);

        BlockingQueue<String> publicErrors = new LinkedBlockingQueue<>();
        BlockingQueue<String> thingPrivateErrors = new LinkedBlockingQueue<>();
        BlockingQueue<String> humanPrivateErrors = new LinkedBlockingQueue<>();

        subscribe(humanSession, "/topic/room/" + code + "/errors", publicErrors);
        subscribe(thingSession, "/user/queue/errors", thingPrivateErrors);
        subscribe(humanSession, "/user/queue/errors", humanPrivateErrors);
        Thread.sleep(200);

        logAppender.list.clear();

        // Попытка сбросить карту №1 «Нечто»
        thingSession.send("/app/room/" + code + "/discard",
                "{\"telegramId\":\"" + thingId + "\",\"cardId\":1}");

        String privErr = thingPrivateErrors.poll(5, TimeUnit.SECONDS);
        assertThat(privErr).isNotNull().contains("INVALID_GAME_ACTION");

        assertThat(publicErrors.poll(400, TimeUnit.MILLISECONDS)).isNull();
        assertThat(humanPrivateErrors.poll(200, TimeUnit.MILLISECONDS)).isNull();

        List<String> logged = logAppender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
        assertThat(logged).anyMatch(line -> line.contains("INVALID_GAME_ACTION"));
        for (String line : logged) {
            assertThat(line).doesNotContain("Нечто");
            assertThat(line).doesNotContain("Заражён");
        }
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
}
