package ru.nechto.performance;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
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
import ru.nechto.model.Card;
import ru.nechto.model.CardName;
import ru.nechto.model.CardType;
import ru.nechto.model.TurnPhase;
import ru.nechto.repository.jpa.RoomJpaRepository;
import ru.nechto.repository.jpa.RoomParticipantJpaRepository;
import ru.nechto.service.GameStartService;

import java.lang.reflect.Field;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Бенчмарк времени отклика сервера по разделу 6 ТЗ:
 * проверка выполнения целевого SLA (>= 95% операций обрабатываются быстрее 2 секунд)
 * на 30+ реальных REST и WebSocket/STOMP операциях полного игрового цикла.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ResponseTimeBenchmarkTest {

    private static final Logger log = LoggerFactory.getLogger(ResponseTimeBenchmarkTest.class);
    private static final double SLA_THRESHOLD_MS = 2000.0;

    @LocalServerPort
    private int port;

    @Autowired
    private GameStartService gameStartService;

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
     * Выполняет замер времени отклика на 31 сквозной REST и STOMP операции (прогрев + серия операций).
     *
     * <p><b>Предусловия (Given):</b> Сервер запущен на случайном порту, выполнен прогрев JVM/JPA и 4 игрока подключены по STOMP.</p>
     *
     * <p><b>Действие (When):</b> Последовательно выполняются и замеряются 6 REST-запросов (создание, вход, чтение,
     * обновление настроек) и 25 STOMP-операций (старт партии, циклы добора, розыгрыша карт действий,
     * сброса карт, обменов, защиты, разрешения паники, реконнекта и подтверждения Огнемёта).</p>
     *
     * <p><b>Ожидаемый результат (Then):</b>
     * Количество замеренных операций &ge; 20, доля операций со временем отклика &lt; 2000 мс составляет &ge; 95%,
     * а 95-й процентиль (p95) строго меньше 2000 мс (раздел 6 ТЗ).
     * </p>
     */
    @Test
    @DisplayName("Бенчмарк раздела 6 ТЗ: >= 95% из 20+ операций быстрее 2000 мс")
    void benchmarkResponseTimes_AtLeast20Operations_95PercentUnder2Seconds() throws Exception {
        // Прогрев контекста (JIT + пул соединений) — не входит в замеры
        String warmupCode = createRoomRest("8001", "Warmup", 6);
        getRoomRest(warmupCode);
        participantJpaRepository.deleteAll();
        roomJpaRepository.deleteAll();

        List<Double> latenciesMs = new ArrayList<>();

        // 1..6: Замер 6 REST-операций
        long t0 = System.nanoTime();
        String code = createRoomRest("8101", "Бенчмарк", 6);
        latenciesMs.add(elapsedMs(t0));

        for (String tgId : List.of("8102", "8103", "8104")) {
            long t = System.nanoTime();
            joinRoomRest(code, tgId);
            latenciesMs.add(elapsedMs(t));
        }

        t0 = System.nanoTime();
        getRoomRest(code);
        latenciesMs.add(elapsedMs(t0));

        t0 = System.nanoTime();
        updateSettingsRest(code, "8101", 8);
        latenciesMs.add(elapsedMs(t0));

        // Подключение 4 клиентов STOMP
        BlockingQueue<String> publicTopic = new LinkedBlockingQueue<>();
        Map<String, StompSession> sessions = new LinkedHashMap<>();
        Map<String, BlockingQueue<String>> privateQueues = new LinkedHashMap<>();
        for (String tgId : List.of("8101", "8102", "8103", "8104")) {
            StompSession s = connectStomp(tgId);
            sessions.put(tgId, s);
            BlockingQueue<String> q = new LinkedBlockingQueue<>();
            privateQueues.put(tgId, q);
            if ("8101".equals(tgId)) {
                subscribe(s, "/topic/room/" + code, publicTopic);
            }
            subscribe(s, "/user/queue/game", q);
        }
        Thread.sleep(200);

        // 7: STOMP /start
        publicTopic.clear();
        t0 = System.nanoTime();
        sessions.get("8101").send("/app/room/" + code + "/start", "{\"telegramId\":\"8101\"}");
        pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                && "IN_PROGRESS".equals(root.path("status").asText()));
        latenciesMs.add(elapsedMs(t0));

        ActiveGameState state = gameStartService.getActiveGame(code).orElseThrow();
        List<String> order = state.getSeatingOrder();
        String p0 = order.get(0);
        String p1 = order.get(1);
        String p2 = order.get(2);
        String p3 = order.get(3);

        // Гарантируем, что p3 является Нечто, чтобы 6 полных циклов ходов не завершили игру раньше замера
        String currentThing = order.stream()
                .filter(id -> state.getRole(id) == ru.nechto.model.PlayerRole.THE_THING)
                .findFirst().orElseThrow();
        if (!currentThing.equals(p3)) {
            var rA = state.getRole(currentThing);
            var rB = state.getRole(p3);
            var hA = new ArrayList<>(state.getHand(currentThing));
            var hB = new ArrayList<>(state.getHand(p3));
            state.setRole(currentThing, rB);
            state.setRole(p3, rA);
            replaceHand(state, currentThing, hB);
            replaceHand(state, p3, hA);
        }

        // 8..27 (20 операций): 5 полных ходов по 4 STOMP-операции (draw -> play/discard -> exchange -> accept/defend)
        for (int round = 0; round < 5; round++) {
            String actor = state.getCurrentTurnPlayerId();
            String next = state.getLivingNeighborInDirection(actor, 1, 1);

            int baseId = 900 + round * 10;
            Card cOffer = new Card(baseId + 1, CardName.AXE, CardType.EVENT, 4, "Топор");
            Card cDiscard = new Card(baseId + 2, CardName.WHISKEY, CardType.EVENT, 4, "Виски");
            Card cReceive = new Card(baseId + 3, CardName.ANALYSIS, CardType.EVENT, 4, "Анализ");
            Card cDraw = new Card(baseId + 4, CardName.SUSPICION, CardType.EVENT, 4, "Подозрение");

            List<Card> actorHand = new ArrayList<>();
            if (actor.equals(p3)) {
                actorHand.add(new Card(1, CardName.THE_THING, CardType.EVENT, 4, "Нечто"));
            }
            actorHand.add(cOffer);
            actorHand.add(cDiscard);
            actorHand.add(new Card(baseId + 5, CardName.LOOK_AROUND, CardType.EVENT, 4, "Гляди по сторонам"));
            if (!actor.equals(p3)) {
                actorHand.add(new Card(baseId + 6, CardName.AXE, CardType.EVENT, 4, "Топор"));
            }
            replaceHand(state, actor, actorHand);

            List<Card> nextHand = new ArrayList<>();
            if (next.equals(p3)) {
                nextHand.add(new Card(1, CardName.THE_THING, CardType.EVENT, 4, "Нечто"));
            }
            nextHand.add(cReceive);
            nextHand.add(new Card(baseId + 7, CardName.NO_THANKS, CardType.EVENT, 4, "Нет уж, спасибо!"));
            nextHand.add(new Card(baseId + 8, CardName.WHISKEY, CardType.EVENT, 4, "Виски"));
            if (!next.equals(p3)) {
                nextHand.add(new Card(baseId + 9, CardName.AXE, CardType.EVENT, 4, "Топор"));
            }
            replaceHand(state, next, nextHand);
            setTopDrawCard(state, cDraw);

            publicTopic.clear();
            long ts = System.nanoTime();
            sessions.get(actor).send("/app/room/" + code + "/draw", "{\"telegramId\":\"" + actor + "\"}");
            pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                    && TurnPhase.PLAY_OR_DISCARD.name().equals(root.path("turnPhase").asText()));
            latenciesMs.add(elapsedMs(ts));

            publicTopic.clear();
            ts = System.nanoTime();
            sessions.get(actor).send("/app/room/" + code + "/discard",
                    "{\"telegramId\":\"" + actor + "\",\"cardId\":" + cDiscard.id() + "}");
            pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                    && TurnPhase.END_TURN_EXCHANGE.name().equals(root.path("turnPhase").asText()));
            latenciesMs.add(elapsedMs(ts));

            publicTopic.clear();
            ts = System.nanoTime();
            sessions.get(actor).send("/app/room/" + code + "/exchange",
                    "{\"telegramId\":\"" + actor + "\",\"cardId\":" + cOffer.id() + "}");
            pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                    && TurnPhase.AWAITING_DEFENSE.name().equals(root.path("turnPhase").asText()));
            latenciesMs.add(elapsedMs(ts));

            publicTopic.clear();
            ts = System.nanoTime();
            if (round % 2 == 0) {
                sessions.get(next).send("/app/room/" + code + "/accept-exchange",
                        "{\"telegramId\":\"" + next + "\",\"cardId\":" + cReceive.id() + "}");
            } else {
                sessions.get(next).send("/app/room/" + code + "/defend",
                        "{\"telegramId\":\"" + next + "\",\"cardId\":" + (baseId + 7) + "}");
            }
            pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                    && TurnPhase.DRAW_CARD.name().equals(root.path("turnPhase").asText()));
            latenciesMs.add(elapsedMs(ts));
        }

        // 28..29: Замер паники GET_OUT и /resolve-panic
        String panicActor = state.getCurrentTurnPlayerId();
        String panicTarget = order.stream().filter(id -> !id.equals(panicActor)).findFirst().orElseThrow();
        setTopDrawCard(state, new Card(97, CardName.GET_OUT, CardType.PANIC, 5, "Убирайся прочь!", "Паника"));
        publicTopic.clear();
        t0 = System.nanoTime();
        sessions.get(panicActor).send("/app/room/" + code + "/draw", "{\"telegramId\":\"" + panicActor + "\"}");
        pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                && TurnPhase.AWAITING_PANIC.name().equals(root.path("turnPhase").asText()));
        latenciesMs.add(elapsedMs(t0));

        publicTopic.clear();
        t0 = System.nanoTime();
        sessions.get(panicActor).send("/app/room/" + code + "/resolve-panic",
                "{\"telegramId\":\"" + panicActor + "\",\"targetTelegramId\":\"" + panicTarget + "\"}");
        pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                && TurnPhase.END_TURN_EXCHANGE.name().equals(root.path("turnPhase").asText()));
        latenciesMs.add(elapsedMs(t0));

        // 30: Замер STOMP /reconnect
        privateQueues.get(p1).clear();
        t0 = System.nanoTime();
        sessions.get(p1).send("/app/room/" + code + "/reconnect", "{\"telegramId\":\"" + p1 + "\"}");
        pollMatching(privateQueues.get(p1), root -> isEvent(root, "PLAYER_PRIVATE_STATE"));
        latenciesMs.add(elapsedMs(t0));

        // 31: Замер завершения партии (/play FLAMETHROWER -> /accept-action GAME_OVER)
        state.setCurrentTurnIndex(state.getPosition(p2));
        state.setTurnPhase(TurnPhase.PLAY_OR_DISCARD);
        replaceHand(state, p2, List.of(
                new Card(980, CardName.FLAMETHROWER, CardType.EVENT, 4, "Огнемёт"),
                new Card(981, CardName.AXE, CardType.EVENT, 4, "Топор"),
                new Card(982, CardName.WHISKEY, CardType.EVENT, 4, "Виски"),
                new Card(983, CardName.SUSPICION, CardType.EVENT, 4, "Подозрение")));

        publicTopic.clear();
        t0 = System.nanoTime();
        sessions.get(p2).send("/app/room/" + code + "/play",
                "{\"telegramId\":\"" + p2 + "\",\"cardId\":980,\"targetTelegramId\":\"" + p3 + "\"}");
        pollMatching(publicTopic, root -> isEvent(root, "GAME_STATE")
                && TurnPhase.AWAITING_DEFENSE.name().equals(root.path("turnPhase").asText()));
        latenciesMs.add(elapsedMs(t0));

        publicTopic.clear();
        t0 = System.nanoTime();
        sessions.get(p3).send("/app/room/" + code + "/accept-action", "{\"telegramId\":\"" + p3 + "\"}");
        pollMatching(publicTopic, root -> isEvent(root, "GAME_OVER"));
        latenciesMs.add(elapsedMs(t0));

        // Вычисление метрик
        List<Double> sorted = new ArrayList<>(latenciesMs);
        Collections.sort(sorted);
        int totalOps = sorted.size();
        long under2sCount = sorted.stream().filter(v -> v < SLA_THRESHOLD_MS).count();
        double under2sPercent = (under2sCount * 100.0) / totalOps;
        double minMs = sorted.get(0);
        double maxMs = sorted.get(totalOps - 1);
        double avgMs = sorted.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        double p50Ms = sorted.get((int) Math.ceil(totalOps * 0.50) - 1);
        double p95Ms = sorted.get((int) Math.ceil(totalOps * 0.95) - 1);

        String summary = String.format(Locale.US,
                "[BENCHMARK SECTION 6] ops=%d, under2000ms=%d (%.2f%%), min=%.2f ms, avg=%.2f ms, p50=%.2f ms, p95=%.2f ms, max=%.2f ms",
                totalOps, under2sCount, under2sPercent, minMs, avgMs, p50Ms, p95Ms, maxMs);
        log.info(summary);
        System.out.println(summary);

        assertThat(totalOps).isGreaterThanOrEqualTo(20);
        assertThat(under2sPercent).isGreaterThanOrEqualTo(95.0);
        assertThat(p95Ms).isLessThan(SLA_THRESHOLD_MS);
    }

    private double elapsedMs(long startNano) {
        return (System.nanoTime() - startNano) / 1_000_000.0;
    }

    private String createRoomRest(String tgId, String name, int maxPlayers) throws Exception {
        String body = """
                {
                  "telegramId": "%s",
                  "username": "user_%s",
                  "displayName": "Игрок %s",
                  "name": "%s",
                  "maxPlayers": %d
                }
                """.formatted(tgId, tgId, tgId, name, maxPlayers);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/rooms"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isIn(200, 201);
        return objectMapper.readTree(resp.body()).path("code").asText();
    }

    private void joinRoomRest(String code, String tgId) throws Exception {
        String body = """
                {
                  "telegramId": "%s",
                  "username": "user_%s",
                  "displayName": "Игрок %s"
                }
                """.formatted(tgId, tgId, tgId);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/rooms/" + code + "/join"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
    }

    private void getRoomRest(String code) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/rooms/" + code))
                .GET()
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
    }

    private void updateSettingsRest(String code, String tgId, int maxPlayers) throws Exception {
        String body = """
                {
                  "telegramId": "%s",
                  "maxPlayers": %d
                }
                """.formatted(tgId, maxPlayers);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/rooms/" + code + "/settings"))
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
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
        long deadline = System.currentTimeMillis() + 5000;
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
