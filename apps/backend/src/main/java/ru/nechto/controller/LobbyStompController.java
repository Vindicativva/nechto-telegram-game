package ru.nechto.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.MessageExceptionHandler;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.annotation.SendToUser;
import org.springframework.stereotype.Controller;
import tools.jackson.databind.ObjectMapper;
import ru.nechto.dto.response.ErrorResponse;
import ru.nechto.dto.response.RoomResponse;
import ru.nechto.dto.ws.JoinRoomMessage;
import ru.nechto.dto.ws.LeaveRoomMessage;
import ru.nechto.dto.ws.StartGameMessage;
import ru.nechto.dto.ws.GameActionMessage;
import ru.nechto.exception.InvalidGameActionException;
import ru.nechto.exception.LobbyException;
import ru.nechto.exception.UnauthorizedException;
import ru.nechto.model.ConnectionStatus;
import ru.nechto.model.TelegramUser;
import ru.nechto.service.RoomService;
import ru.nechto.service.GameTurnService;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Контроллер обработки WebSocket/STOMP сообщений для лобби игровой комнаты.
 */
@Controller
public class LobbyStompController {
    private static final Logger log = LoggerFactory.getLogger(LobbyStompController.class);

    private final RoomService roomService;
    private final SimpMessagingTemplate messagingTemplate;
    private final ObjectMapper objectMapper;
    private final GameTurnService gameTurnService;

    public LobbyStompController(RoomService roomService,
                                SimpMessagingTemplate messagingTemplate,
                                ObjectMapper objectMapper,
                                GameTurnService gameTurnService) {
        this.roomService = roomService;
        this.messagingTemplate = messagingTemplate;
        this.objectMapper = objectMapper;
        this.gameTurnService = gameTurnService;
    }

    /**
     * Обработка подключения к комнате через STOMP: @MessageMapping("/room/{code}/join").
     * Проверяет заполненность комнаты, статус LOBBY и отсутствие дубликатов участников.
     */
    @MessageMapping("/room/{code}/join")
    public void joinRoom(@DestinationVariable String code,
                         @Payload Object rawPayload,
                         SimpMessageHeaderAccessor headerAccessor) {
        JoinRoomMessage message = parsePayload(rawPayload, JoinRoomMessage.class);
        if (message == null || message.getTelegramId() == null || message.getTelegramId().isBlank()) {
            throw new UnauthorizedException("Отсутствуют данные пользователя Telegram");
        }

        String normalizedCode = code.trim().toUpperCase(Locale.ROOT);
        TelegramUser user = TelegramUser.of(
                message.getTelegramId(),
                message.getUsername(),
                message.getDisplayName()
        );

        Map<String, Object> sessionAttributes = headerAccessor.getSessionAttributes();
        if (sessionAttributes != null) {
            sessionAttributes.put("roomCode", normalizedCode);
            sessionAttributes.put("telegramId", message.getTelegramId());
        }

        RoomResponse response = roomService.joinRoom(normalizedCode, user);
        log.info("STOMP Player joined room {}: telegramId={}", normalizedCode, message.getTelegramId());
    }

    /**
     * Обработка явного выхода игрока из комнаты через STOMP: @MessageMapping("/room/{code}/leave").
     * При выходе хоста права передаются участнику с самым ранним joinedAt.
     */
    @MessageMapping("/room/{code}/leave")
    public void leaveRoom(@DestinationVariable String code,
                          @Payload(required = false) Object rawPayload,
                          SimpMessageHeaderAccessor headerAccessor) {
        String normalizedCode = code.trim().toUpperCase(Locale.ROOT);
        if (headerAccessor.getSessionAttributes() != null) {
            headerAccessor.getSessionAttributes().put("roomCode", normalizedCode);
        }

        LeaveRoomMessage message = parsePayload(rawPayload, LeaveRoomMessage.class);
        String telegramId = message != null && message.getTelegramId() != null ?
                message.getTelegramId().trim() : null;

        if (telegramId == null && headerAccessor.getSessionAttributes() != null) {
            telegramId = (String) headerAccessor.getSessionAttributes().get("telegramId");
        }

        if (telegramId == null || telegramId.isBlank()) {
            throw new UnauthorizedException("Отсутствуют данные пользователя Telegram");
        }

        roomService.leaveRoom(normalizedCode, telegramId);

        if (headerAccessor.getSessionAttributes() != null) {
            headerAccessor.getSessionAttributes().remove("roomCode");
            headerAccessor.getSessionAttributes().remove("telegramId");
        }
        log.info("STOMP Player left room {}: telegramId={}", normalizedCode, telegramId);
    }

    /**
     * Команда запуска игры создателем комнаты: @MessageMapping("/room/{code}/start").
     * Выполняет валидацию числа участников (от 4 до 12 человек).
     */
    @MessageMapping("/room/{code}/start")
    public void startGame(@DestinationVariable String code,
                          @Payload(required = false) Object rawPayload,
                          SimpMessageHeaderAccessor headerAccessor) {
        String normalizedCode = code.trim().toUpperCase(Locale.ROOT);
        if (headerAccessor.getSessionAttributes() != null) {
            headerAccessor.getSessionAttributes().put("roomCode", normalizedCode);
        }

        StartGameMessage message = parsePayload(rawPayload, StartGameMessage.class);
        String telegramId = message != null && message.getTelegramId() != null ?
                message.getTelegramId().trim() : null;

        if (telegramId == null && headerAccessor.getSessionAttributes() != null) {
            telegramId = (String) headerAccessor.getSessionAttributes().get("telegramId");
        }

        if (telegramId == null || telegramId.isBlank()) {
            throw new UnauthorizedException("Отсутствуют данные пользователя Telegram");
        }

        roomService.startGame(normalizedCode, telegramId);
        log.info("STOMP Game started in room {}: by telegramId={}", normalizedCode, telegramId);
    }

    @MessageMapping("/room/{code}/draw")
    public void drawCard(@DestinationVariable String code, @Payload Object rawPayload,
                         SimpMessageHeaderAccessor headerAccessor) {
        GameActionMessage message = parsePayload(rawPayload, GameActionMessage.class);
        gameTurnService.drawCard(code, resolveTelegramId(code, message, headerAccessor));
    }

    @MessageMapping("/room/{code}/discard")
    public void discardCard(@DestinationVariable String code, @Payload Object rawPayload,
                            SimpMessageHeaderAccessor headerAccessor) {
        GameActionMessage message = parsePayload(rawPayload, GameActionMessage.class);
        if (message == null || message.getCardId() == null) throw new UnauthorizedException("Не указана карта");
        gameTurnService.discardCard(code, resolveTelegramId(code, message, headerAccessor), message.getCardId());
    }

    @MessageMapping("/room/{code}/play")
    public void playCard(@DestinationVariable String code, @Payload Object rawPayload,
                         SimpMessageHeaderAccessor headerAccessor) {
        GameActionMessage message = parsePayload(rawPayload, GameActionMessage.class);
        if (message == null || message.getCardId() == null) throw new UnauthorizedException("Не указана карта");
        gameTurnService.playCard(code, resolveTelegramId(code, message, headerAccessor), message.getCardId(),
                message.getTargetTelegramId(), message.getTargetCardId());
    }

    @MessageMapping("/room/{code}/exchange")
    public void exchangeCards(@DestinationVariable String code, @Payload Object rawPayload,
                              SimpMessageHeaderAccessor headerAccessor) {
        GameActionMessage message = parsePayload(rawPayload, GameActionMessage.class);
        if (message == null || message.getCardId() == null) {
            throw new UnauthorizedException("Не указана карта для обмена");
        }
        gameTurnService.beginExchange(code, resolveTelegramId(code, message, headerAccessor), message.getCardId());
    }

    @MessageMapping("/room/{code}/accept-exchange")
    public void acceptExchange(@DestinationVariable String code, @Payload Object rawPayload,
                               SimpMessageHeaderAccessor headerAccessor) {
        GameActionMessage message = parsePayload(rawPayload, GameActionMessage.class);
        if (message == null || message.getCardId() == null) throw new UnauthorizedException("Не указана карта");
        gameTurnService.acceptExchange(code, resolveTelegramId(code, message, headerAccessor), message.getCardId());
    }

    @MessageMapping("/room/{code}/defend")
    public void defend(@DestinationVariable String code, @Payload Object rawPayload,
                       SimpMessageHeaderAccessor headerAccessor) {
        GameActionMessage message = parsePayload(rawPayload, GameActionMessage.class);
        if (message == null || message.getCardId() == null) throw new UnauthorizedException("Не указана карта защиты");
        gameTurnService.defend(code, resolveTelegramId(code, message, headerAccessor), message.getCardId());
    }

    @MessageMapping("/room/{code}/select-card")
    public void selectCard(@DestinationVariable String code, @Payload Object rawPayload,
                           SimpMessageHeaderAccessor headerAccessor) {
        GameActionMessage message = parsePayload(rawPayload, GameActionMessage.class);
        if (message == null || message.getCardId() == null) throw new UnauthorizedException("Не указана карта");
        gameTurnService.selectPerseveranceCard(code, resolveTelegramId(code, message, headerAccessor), message.getCardId());
    }

    /**
     * Разрешает интерактивную карту паники (AWAITING_PANIC).
     */
    @MessageMapping("/room/{code}/resolve-panic")
    public void resolvePanic(@DestinationVariable String code, @Payload Object rawPayload,
                             SimpMessageHeaderAccessor headerAccessor) {
        GameActionMessage message = parsePayload(rawPayload, GameActionMessage.class);
        String telegramId = resolveTelegramId(code, message, headerAccessor);
        gameTurnService.resolvePanic(code, telegramId, message);
    }

    @MessageMapping("/room/{code}/declare-no-humans")
    public void declareNoHumans(@DestinationVariable String code, SimpMessageHeaderAccessor headerAccessor) {
        if (headerAccessor.getUser() == null) throw new UnauthorizedException();
        gameTurnService.declareNoHumans(code, headerAccessor.getUser().getName());
    }

    /**
     * Немедленное подтверждение ожидающего действия (например, при отсутствии карты защиты).
     */
    @MessageMapping("/room/{code}/accept-action")
    public void acceptAction(@DestinationVariable String code,
                             @Payload(required = false) Object rawPayload,
                             SimpMessageHeaderAccessor headerAccessor) {
        GameActionMessage message = parsePayload(rawPayload, GameActionMessage.class);
        gameTurnService.acceptAction(code, resolveTelegramId(code, message, headerAccessor));
    }

    /**
     * Восстанавливает соединение игрока в активной партии в пределах 5-минутного окна реконнекта (ТЗ 4.1.2.2).
     */
    @MessageMapping("/room/{code}/reconnect")
    public void reconnect(@DestinationVariable String code,
                          @Payload(required = false) Object rawPayload,
                          SimpMessageHeaderAccessor headerAccessor) {
        String normalizedCode = code.trim().toUpperCase(Locale.ROOT);
        GameActionMessage message = parsePayload(rawPayload, GameActionMessage.class);
        String telegramId = resolveTelegramId(normalizedCode, message, headerAccessor);
        boolean statusUpdated = roomService.updatePlayerConnectionStatus(normalizedCode, telegramId, ConnectionStatus.ONLINE);
        if (!statusUpdated) {
            gameTurnService.handlePlayerReconnected(normalizedCode, telegramId);
        }
        log.info("STOMP Player reconnected in room {}: telegramId={}", normalizedCode, telegramId);
    }

    private String resolveTelegramId(GameActionMessage message, SimpMessageHeaderAccessor headerAccessor) {
        return resolveTelegramId(null, message, headerAccessor);
    }

    private String resolveTelegramId(String code, GameActionMessage message, SimpMessageHeaderAccessor headerAccessor) {
        String telegramId = message != null && message.getTelegramId() != null
                ? message.getTelegramId().trim() : null;
        if ((telegramId == null || telegramId.isBlank()) && headerAccessor.getSessionAttributes() != null) {
            telegramId = (String) headerAccessor.getSessionAttributes().get("telegramId");
        }
        if ((telegramId == null || telegramId.isBlank()) && headerAccessor.getUser() != null) {
            telegramId = headerAccessor.getUser().getName();
        }
        if (telegramId == null || telegramId.isBlank()) throw new UnauthorizedException();
        if (headerAccessor.getSessionAttributes() != null) {
            if (code != null && !code.isBlank()) {
                headerAccessor.getSessionAttributes().putIfAbsent("roomCode", code.trim().toUpperCase(Locale.ROOT));
            }
            headerAccessor.getSessionAttributes().putIfAbsent("telegramId", telegramId);
        }
        return telegramId;
    }

    /**
     * Обработка ошибок в STOMP контроллере.
     * Игровые ошибки ({@link InvalidGameActionException}) отправляются строго персонально отправителю
     * и не логируются с текстом сообщения для исключения утечки ролей/карт (п. 4.1.5 ТЗ).
     */
    @MessageExceptionHandler
    @SendToUser(destinations = "/queue/errors", broadcast = false)
    public String handleLobbyException(LobbyException ex, SimpMessageHeaderAccessor headerAccessor) {
        String sessionId = headerAccessor.getSessionId();
        boolean isGameError = ex instanceof InvalidGameActionException;
        if (isGameError) {
            log.warn("STOMP game action rejected [{}] for session {}", ex.getCode(), sessionId);
        } else {
            log.warn("STOMP Exception [{}] for session {}: {}", ex.getCode(), sessionId, ex.getMessage());
        }

        ErrorResponse errorResponse = new ErrorResponse(
                ex.getStatus().value(),
                "/app/room",
                ex.getCode(),
                ex.getMessage(),
                List.of()
        );

        String errorJson;
        try {
            errorJson = objectMapper.writeValueAsString(errorResponse);
        } catch (Exception e) {
            log.error("Failed to serialize error response for STOMP", e);
            return "{\"error\":{\"code\":\"" + ex.getCode() + "\"}}";
        }

        if (!isGameError) {
            String roomCode = (headerAccessor.getSessionAttributes() != null) ?
                    (String) headerAccessor.getSessionAttributes().get("roomCode") : null;

            if (roomCode == null) {
                String dest = headerAccessor.getDestination();
                if (dest != null && dest.contains("/room/")) {
                    String[] parts = dest.split("/room/");
                    if (parts.length > 1) {
                        roomCode = parts[1].split("/")[0].toUpperCase(Locale.ROOT);
                    }
                }
            }

            if (roomCode != null) {
                messagingTemplate.convertAndSend("/topic/room/" + roomCode + "/errors", errorJson);
            }
        }
        return errorJson;
    }

    private <T> T parsePayload(Object rawPayload, Class<T> targetClass) {
        if (rawPayload == null) return null;
        if (targetClass.isInstance(rawPayload)) {
            return targetClass.cast(rawPayload);
        }
        try {
            if (rawPayload instanceof byte[] bytes) {
                return objectMapper.readValue(new String(bytes, StandardCharsets.UTF_8), targetClass);
            }
            return objectMapper.readValue(rawPayload.toString(), targetClass);
        } catch (Exception e) {
            log.warn("Failed to parse {} from payload ({})", targetClass.getSimpleName(), e.getClass().getSimpleName());
            return null;
        }
    }
}
