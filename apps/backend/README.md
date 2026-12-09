# Нечто — Backend Service

Серверная часть для Telegram Mini App «Нечто» на Java с использованием Spring Boot 4, Spring Data JPA, PostgreSQL 16, Flyway, OpenAPI (Swagger UI) и Docker Compose.

---

## Технологический стек

- **Java:** 25
- **Spring Boot:** 4
- **ORM / СУБД:** Spring Data JPA (Hibernate 7) + PostgreSQL 16
- **Миграции БД:** Flyway (схема `V1__init_rooms_and_participants.sql`)
- **WebSocket:** Spring WebSocket Handler и брокер сообщений STOMP (`/ws-game`, `/topic/room/{code}`)
- **API Документация:** SpringDoc OpenAPI 3.0 / Swagger UI
- **Безопасность и валидация:** Jakarta Validation, санитизация XSS/HTML и управляющих символов
- **Тестирование:** JUnit 5 (Unit, Integration, Concurrency, WebSocket/STOMP, E2E, Zero-Trust Audit, Performance Benchmark), MockMvc, AssertJ, Mockito (326 тестов)

---

## Документация API

- **Интерактивный Swagger UI:** [http://localhost:8080/swagger-ui.html](http://localhost:8080/swagger-ui.html)
- **Спецификация OpenAPI 3.0 JSON:** [http://localhost:8080/v3/api-docs](http://localhost:8080/v3/api-docs)
- **Полное руководство для фронтенд-разработчика:** [../../docs/API.md](../../docs/API.md)

### Базовые эндпоинты управления комнатами
- `POST /api/rooms` (а также `POST /api/v1/rooms`) — создание комнаты с серверной валидацией имени (`1–32` символа) и вместимости (`4–12` человек)
- `GET /api/rooms/{code}` (а также `GET /api/v1/rooms/{code}`) — проверка существования и доступности комнаты
- `POST /api/rooms/{code}/join` — подключение к комнате
- `POST /api/rooms/{code}/leave` — выход из комнаты
- `PATCH /api/rooms/{code}/settings` — изменение вместимости хостом комнаты
- `POST /api/rooms/{code}/start` — запуск игры хостом (строгая валидация диапазона 4–12 игроков)

### WebSocket STOMP эндпоинты (`/ws-game`):
- Подключение: `ws://localhost:8080/ws-game` (аутентификация Principal через header `telegramId` или query-параметр)
- Брокер топиков: `/topic/room/{code}` (рассылка событий `ROOM_STATE`, публичного `GAME_STATE` и финального `GAME_OVER`)
- Личные защищенные очереди: `/user/queue/game` (рассылка скрытого `PLAYER_PRIVATE_STATE` с ролью и картами)
- Команды: `/app/room/{code}/join`, `/app/room/{code}/leave`, `/app/room/{code}/start`, `/app/room/{code}/draw`, `/app/room/{code}/discard`, `/app/room/{code}/play`, `/app/room/{code}/exchange`, `/app/room/{code}/accept-exchange`, `/app/room/{code}/defend`, `/app/room/{code}/accept-action`, `/app/room/{code}/select-card`, `/app/room/{code}/resolve-panic`, `/app/room/{code}/reconnect`
- Топик ошибок: `/topic/room/{code}/errors` и `/user/queue/errors`
- 5-минутный Grace Period хоста: при сетевом сбое (`SessionDisconnectEvent`) права хоста удерживаются 5 минут перед автопередачей игроку с самым ранним `joinedAt`

---

## Быстрый запуск через Docker Compose

Из корня репозитория:

```bash
# 1. Создайте файл .env из примера
cp .env.example .env

# 2. Соберите и запустите сервисы
docker compose up --build -d
```

Сервисы:
- HTTP API: `http://localhost:8080/api`
- Swagger UI: `http://localhost:8080/swagger-ui.html`
- WebSocket: `ws://localhost:8080/ws`
- PostgreSQL: `localhost:5432`

---

## Локальный запуск (Maven Wrapper)

```bash
# Windows
.\mvnw.cmd spring-boot:run

# Linux / macOS
chmod +x mvnw
./mvnw spring-boot:run
```

---

## Автоматическое тестирование

Каждый тестовый метод в кодовой базе снабжен подробным JavaDoc с секциями **Given**, **When**, **Then**.

### Запуск всех тестов:
```bash
# Windows
.\mvnw.cmd clean test

# Linux / macOS
./mvnw clean test
```

### Структура тестов:
1. **Модульные тесты (Unit Tests):**
   - `GamePanicCardsTest` — все 12 карт паники по ТЗ 4.2.5.5 (мгновенные и интерактивные, включая таймауты).
   - `GameEliminationVictoryReconnectTest` — выбытие игроков (включая лимит 4 карт «Заражение!»), все 3 условия победы и `GAME_OVER`, 5-минутный реконнект и авто-выбытие по ТЗ 4.1.2.2, 4.2.8, 4.2.9.
   - `GameStartServiceTest` — рассадка игроков за столом (позиции 0..N-1), направление хода CLOCKWISE, раздача по 4 карты каждому, автоматическое назначение ролей (THE_THING ровно 1 держателю карты №1, остальным N-1 участникам HUMAN), перевод статуса в IN_PROGRESS (IN_GAME), безопасность публичного GAME_STATE (полное отсутствие карт и ролей), блокировка повторного запуска (RoomAlreadyStartedException), валидация хоста и лимитов 4–12 игроков, жизненный цикл ActiveGameState в памяти.
   - `DeckFactoryTest` — генерация колоды по реестру 108 карт (Таблица А.3), выборка по числу игроков для всех $N \in [4..12]$, инварианты стартовой раздачи (ровно 1 «Нечто», отсутствие паники и заражения на руках, ровно 4 карты каждому), сборка колоды добора.
   - `CardModelTest` — доменные классы `Card`, `CardType` (`EVENT`, `PANIC`), `CardName` (31 имя карт, русские наименования, предикаты).
   - `PlayerTest` — доменная модель игрока `Player` (id, telegramId, username, isHost, connectedAt, конвертация, equals/hashCode).
   - `RoomModelTest` — доменная модель комнаты `Room` (code, name, maxPlayers, players, status, флаг готовности, управление игроками).
   - `InMemoryRoomRepositoryTest` — потокобезопасный in-memory репозиторий на базе `ConcurrentHashMap` (сохранение, регистронезависимый поиск, удаление, 20 конкурентных потоков).
   - `RoomCodeGeneratorTest` — генерация безопасных кодов длины 6, проверка коллизий (JPA и InMemory), inviteLink.
   - `RoomServiceCreateTest` — создание комнат, граничные значения, лимиты, роли.
   - `RoomServiceGetTest` — регистронезависимый поиск, 404, невалидные коды.
   - `RoomServiceJoinTest` — подключение, динамика флага готовности, идемпотентный reconnect, заполненные комнаты.
   - `RoomServiceLeaveTest` — уменьшение счетчика, Host Migration (ранний joinedAt), удаление пустых комнат.
   - `RoomServiceSettingsTest` — изменение maxPlayers, права создателя, проверки лимитов.
   - `InputValidatorTest` — валидация кодов, имен игроков (XSS/контрольные символы), лимитов.
2. **Интеграционные тесты REST API:**
   - `RoomControllerApiRoomsTest` — сквозные тесты `POST /api/rooms` и `GET /api/rooms/{code}`, валидация 1–32 символов и 4–12 игроков, проверка ошибок 400, 401, 404, 409.
   - `RoomControllerIntegrationTest` — сквозной HTTP-жизненный цикл, единый формат ошибок (400, 401, 403, 404, 409, 500), маскирование SQL.
   - `RoomControllerTest` — расширенные тесты контроллера.
3. **Многопоточные тесты конкурентности (Concurrency Tests):**
   - `RoomConcurrencyIntegrationTest` — гонка 10 потоков за 1 свободное место (ровно 1 успешный вход, 9 отказов 409), параллельные дублирующие запросы.
4. **Интеграционные тесты слоя БД:**
   - `RoomDatabaseIntegrationTest` — персистентность при перезапуске, Flyway-миграции, атомарность, безопасность.
5. **WebSocket и STOMP тесты:**
   - `FullGameE2EIntegrationTest` — сквозные E2E-тесты полной партии (REST лобби -> STOMP старт -> добор, сброс, паника, защита, заражение, 5-минутный реконнект, 4 инфекции, `/accept-action`) по всем 3 условиям победы.
   - `DataSecurityAndZeroTrustAuditTest` — аудит отсутствия утечек ролей и закрытых карт в публичных WebSocket-сообщениях, чужих приватных очередях, ошибках и серверных логах (п. 4.1.5 ТЗ).
   - `ResponseTimeBenchmarkTest` — бенчмарк времени отклика на 32 операциях по разделу 6 ТЗ (`100% < 2000 мс`, `p95=9.23 мс`).
   - `GamePanicVictoryReconnectStompIntegrationTest` — STOMP разрешение карт паники (`/app/room/{code}/resolve-panic`), восстановление игрока по `/app/room/{code}/reconnect` с доставкой `PLAYER_PRIVATE_STATE`, публикация события `GAME_OVER` и финализация комнаты в БД.
   - `GameStartStompIntegrationTest` — сквозной STOMP запуск игры (`/app/room/{code}/start`), проверка рассылки `GAME_STATE` в топик комнаты без ролей и карт, персональная доставка скрытого `PLAYER_PRIVATE_STATE` каждому игроку в `/user/queue/game`, отказ при повторном запуске (`ROOM_ALREADY_STARTED`).
   - `RoomWebSocketIntegrationTest` — начальный `room:state_sync`, `room:player_joined`, `room:player_left`, `room:host_changed`, `room:settings_updated`, `room:player_connection_changed`.
   - `LobbyStompIntegrationTest` — STOMP `/ws-game` подключение, рассылка `ROOM_STATE`, идемпотентный реконнект без дубликатов, отказ при заполнении (`ROOM_FULL`) и начатой игре (`ROOM_ALREADY_STARTED`), передача прав при выходе, запуск игры хостом и отказ при < 4 игроках или не-хосте.
   - `LobbyHostMigrationTest` — немедленная передача прав при явном выходе хоста, удержание прав в течение 5 минут при дисконнекте, автопередача по истечении 5 минут, сохранение прав при возвращении хоста до истечения таймаута, проверка диапазона 4–12 игроков.
   - `RoomStartGameIntegrationTest` — REST эндпоинт `POST /api/rooms/{code}/start` (200 OK при 4 игроках, 409 NOT_ENOUGH_PLAYERS, 403 FORBIDDEN_NOT_CREATOR, 401 UNAUTHORIZED).
   - `LobbyDisconnectEventListenerTest` — обработка `SessionDisconnectEvent`, перевод в `DISCONNECTED` с фиксацией таймаута.
