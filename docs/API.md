# Документация REST API и WebSocket-протокола «Нечто» (Stay Away!)

Данный документ содержит полное описание контрактов REST API и WebSocket-протокола бэкенда для интеграции с клиентом (Frontend / Telegram Mini App).

> **Официальная спецификация протокола лобби (PO-4):** [docs/api/lobby-protocol.md](api/lobby-protocol.md) (содержит детальные схемы DTO, события JOIN_ROOM, LEAVE_ROOM, START_GAME, схему ROOM_STATE, Sequence-диаграммы и требования ТЗ 4.1.1.2 / 4.2.1).

> **Официальная спецификация игрового протокола (PO-6):** [docs/api/gameplay-protocol.md](api/gameplay-protocol.md) (содержит спецификацию игрового стола, Zero Trust скрытой рассылки карт, 3 фаз хода DRAW/PLAY/EXCHANGE и клиентских команд).

---

## 1. Общие сведения и интерактивная документация (Swagger)

- **Базовый URL API:** `http://localhost:8080/api` или `http://localhost:8080/api/v1`
- **Swagger UI (OpenAPI 3.0):** [http://localhost:8080/swagger-ui.html](http://localhost:8080/swagger-ui.html)
- **OpenAPI JSON спецификация:** [http://localhost:8080/v3/api-docs](http://localhost:8080/v3/api-docs)
- **WebSocket URL:** `ws://localhost:8080/ws`

---

## 1.1. Доменная модель

Бэкенд оперирует следующими ключевыми доменными сущностями:
- **`Player` (Игрок):**
  - `id`: уникальный внутренний идентификатор игрока
  - `telegramId`: числовой/строковый ID пользователя в Telegram
  - `username`: имя пользователя в Telegram или никнейм
  - `isHost`: флаг, является ли данный игрок создателем (хостом) комнаты
  - `connectedAt`: временная метка подключения к комнате
- **`Room` (Игровая комната):**
  - `code`: уникальный 6-значный буквенно-цифровой публичный код (`^[A-Z0-9]{6}$`)
  - `name`: название комнаты (1–32 символа)
  - `maxPlayers`: максимальная вместимость лобби (4–12 участников)
  - `players`: список участников лобби
  - `status`: текущий статус комнаты (`LOBBY`, `IN_PROGRESS`, `FINISHED`, `ARCHIVED`)

---

## 2. Аутентификация и идентификация пользователя Telegram

При выполнении HTTP-запросов клиент идентифицирует пользователя Telegram через HTTP-заголовки (или поля в теле запроса):

| Заголовок | Тип | Обязательный | Описание |
| :--- | :--- | :--- | :--- |
| `X-Telegram-Id` | `String` / `Long` | Да | Уникальный цифровой ID пользователя в Telegram (например, `"123456789"`) |
| `X-Telegram-Username` | `String` | Нет | Username пользователя в Telegram (например, `"ivan_ivanov"`) |
| `X-Telegram-Display-Name` | `String` | Нет | Отображаемое имя игрока (1–64 символа, без HTML-тегов) |

*Примечание:* Если заголовки не переданы, значения `telegramId`, `username`, `displayName` могут быть переданы в JSON-теле запроса (в зависимости от эндпоинта). Если идентификатор пользователя не передан ни в заголовке, ни в теле, сервер возвращает `401 Unauthorized`.

---

## 3. Единый формат ответов об ошибках

Все HTTP-ошибки возвращаются в строго стандартизированной JSON-структуре:

```json
{
  "timestamp": "2026-10-29T12:15:30.123Z",
  "status": 409,
  "path": "/api/v1/rooms/X7K9M2/join",
  "error": {
    "code": "ROOM_FULL",
    "message": "Комната заполнена",
    "details": []
  }
}
```

### Формат ошибки валидации (`400 Bad Request` / `VALIDATION_ERROR`):

```json
{
  "timestamp": "2026-10-29T12:16:00.000Z",
  "status": 400,
  "path": "/api/v1/rooms",
  "error": {
    "code": "VALIDATION_ERROR",
    "message": "Ошибка валидации входных параметров",
    "details": [
      {
        "field": "maxPlayers",
        "issue": "Количество участников должно быть в диапазоне от 4 до 12"
      },
      {
        "field": "name",
        "issue": "Название комнаты должно содержать от 1 до 32 символов"
      }
    ]
  }
}
```

### Сводная таблица кодов ошибок:

| HTTP Статус | Код ошибки (`error.code`) | Описание ситуации |
| :--- | :--- | :--- |
| `400 Bad Request` | `VALIDATION_ERROR` | Некорректные параметры DTO (`name`, `maxPlayers` и др.) |
| `400 Bad Request` | `INVALID_ROOM_CODE` | Неверный формат кода комнаты (должен быть `^[A-Z0-9]{4,12}$`) |
| `400 Bad Request` | `INVALID_PLAYER_NAME` | Имя игрока пустое, > 64 символов или содержит HTML-теги/управляющие символы |
| `400 Bad Request` | `INVALID_MAX_PLAYERS` | Попытка установить `maxPlayers` меньше текущего количества участников в комнате |
| `401 Unauthorized` | `UNAUTHORIZED` | Отсутствует `X-Telegram-Id` и идентификатор пользователя в теле |
| `403 Forbidden` | `FORBIDDEN_NOT_CREATOR` | Попытка изменить настройки комнаты не создателем |
| `404 Not Found` | `ROOM_NOT_FOUND` | Комната с данным кодом не найдена или была удалена |
| `409 Conflict` | `ROOM_FULL` | В комнате достигнут лимит игроков `maxPlayers` |
| `409 Conflict` | `ROOM_ALREADY_STARTED` | Попытка входа или смены настроек, когда статус не `LOBBY` |
| `409 Conflict` | `ACTIVE_ROOM_ALREADY_EXISTS` | У данного пользователя уже есть активная созданная комната |
| `500 Internal Server Error` | `INTERNAL_SERVER_ERROR` | Внутренняя ошибка сервера (детали SQL и стектрейсы маскируются) |

---

## 4. Спецификация REST API

### 4.1. Проверка работоспособности (Healthcheck)
`GET /api/health`
- **Ответ (`200 OK`):**
  ```text
  Hello, Nechto!
  ```

---

### 4.2. Создание игровой комнаты
`POST /api/rooms` или `POST /api/v1/rooms`

**Заголовки:**
- `X-Telegram-Id: 123456789`
- `X-Telegram-Username: ivan_ivanov` *(опционально)*
- `X-Telegram-Display-Name: Иван` *(опционально)*
- `Content-Type: application/json`

**Тело запроса:**
```json
{
  "name": "Вечерняя партия",
  "maxPlayers": 8
}
```

*Серверная валидация:*
- `name`: обязательное поле, от 1 до 32 символов, без недопустимых управляющих символов.
- `maxPlayers`: обязательное поле, допустимый диапазон от 4 до 12 человек.

**Успешный ответ (`201 Created`):**
```json
{
  "id": "e4eaaaf2-d142-11e1-b3e4-080027620cdd",
  "code": "X7K9M2",
  "inviteLink": "https://t.me/StayAwayGameBot/app?startapp=X7K9M2",
  "name": "Вечерняя партия",
  "creatorId": "123456789",
  "status": "LOBBY",
  "maxPlayers": 8,
  "currentPlayersCount": 1,
  "isReadyToStart": false,
  "players": [
    {
      "telegramId": "123456789",
      "username": "ivan_ivanov",
      "displayName": "Иван",
      "isCreator": true,
      "connectionStatus": "ONLINE",
      "joinedAt": "2026-10-29T12:00:00.000Z",
      "disconnectedAt": null
    }
  ],
  "createdAt": "2026-10-29T12:00:00.000Z"
}
```

**Ошибки:**
- `400 Bad Request` (`VALIDATION_ERROR`, `INVALID_PLAYER_NAME`)
- `401 Unauthorized` (`UNAUTHORIZED`)
- `409 Conflict` (`ACTIVE_ROOM_ALREADY_EXISTS`)

---

### 4.3. Получение информации о комнате
`GET /api/rooms/{code}` или `GET /api/v1/rooms/{code}`

Позволяет проверить существование и текущую доступность комнаты (статус `LOBBY`, `currentPlayersCount`, `maxPlayers`, `isReadyToStart`).
Поиск кода регистронезависим (например, `"x7k9m2"` и `"X7K9M2"` эквивалентны).

**Успешный ответ (`200 OK`):**
Структура `RoomResponse` (аналогично созданию).

**Ошибки:**
- `400 Bad Request` (`INVALID_ROOM_CODE`)
- `404 Not Found` (`ROOM_NOT_FOUND`)

---

### 4.4. Подключение к комнате (Join Room)
`POST /api/v1/rooms/{code}/join`

**Заголовки или тело запроса:**
```json
{
  "telegramId": "987654321",
  "username": "petr_petrov",
  "displayName": "Петр"
}
```

**Успешный ответ (`200 OK`):**
Обновленный объект `RoomResponse`.
- Запрос **идемпотентен**: повторный вызов от уже зарегистрированного игрока не дублирует запись, восстанавливает статус соединения в `ONLINE` и возвращает `200 OK` (даже если комната полностью заполнена).
- При наборе 4 игроков поле `isReadyToStart` автоматически становится `true`.

**Ошибки:**
- `400 Bad Request` (`INVALID_ROOM_CODE`, `INVALID_PLAYER_NAME`)
- `401 Unauthorized` (`UNAUTHORIZED`)
- `404 Not Found` (`ROOM_NOT_FOUND`)
- `409 Conflict` (`ROOM_FULL`, `ROOM_ALREADY_STARTED`)

---

### 4.5. Выход из комнаты (Leave Room)
`POST /api/v1/rooms/{code}/leave`

**Заголовки:**
- `X-Telegram-Id: 987654321` *(или в JSON теле: `{"telegramId": "987654321"}`)*

**Успешный ответ (`200 OK`):**
Обновленный объект `RoomResponse`.
- При выходе создателя комната передает права хоста (`creatorId` и `isCreator = true`) участнику с самым ранним временем подключения (`joinedAt`).
- При выходе последнего игрока комната в статусе `LOBBY` автоматически удаляется.

**Ошибки:**
- `400 Bad Request` (`INVALID_ROOM_CODE`)
- `401 Unauthorized` (`UNAUTHORIZED`)
- `404 Not Found` (`ROOM_NOT_FOUND`)

---

### 4.6. Изменение настроек комнаты
`PATCH /api/v1/rooms/{code}/settings`

**Заголовки:**
- `X-Telegram-Id: 123456789` *(ID создателя)*
- `Content-Type: application/json`

**Тело запроса:**
```json
{
  "maxPlayers": 10
}
```

**Успешный ответ (`200 OK`):**
Обновленный объект `RoomResponse`.

**Ошибки:**
- `400 Bad Request` (`VALIDATION_ERROR`, `INVALID_MAX_PLAYERS`)
- `401 Unauthorized` (`UNAUTHORIZED`)
- `403 Forbidden` (`FORBIDDEN_NOT_CREATOR`)
- `404 Not Found` (`ROOM_NOT_FOUND`)
- `409 Conflict` (`ROOM_ALREADY_STARTED`)

---

### 4.7. Запуск игры (Start Game)
`POST /api/rooms/{code}/start` или `POST /api/v1/rooms/{code}/start`

Запускает партию в комнате. Доступно только создателю комнаты (хосту).
Выполняется строгая проверка числа участников: допустимо **от 4 до 12 игроков включительно**.

**Заголовки:**
- `X-Telegram-Id: 123456789` *(ID создателя)*

**Тело запроса (опционально, если передан заголовок):**
```json
{
  "telegramId": "123456789"
}
```

**Успешный ответ (`200 OK`):**
Обновленный объект `RoomResponse` со статусом `IN_PROGRESS`:
```json
{
  "id": "e4eaaaf2-d142-11e1-b3e4-080027620cdd",
  "code": "X7K9M2",
  "name": "Вечерняя партия",
  "creatorId": "123456789",
  "status": "IN_PROGRESS",
  "maxPlayers": 8,
  "currentPlayersCount": 4,
  "isReadyToStart": true,
  "players": [ ... ],
  "createdAt": "2026-10-29T12:00:00.000Z"
}
```

**Ошибки:**
- `400 Bad Request` (`INVALID_ROOM_CODE`)
- `401 Unauthorized` (`UNAUTHORIZED`)
- `403 Forbidden` (`FORBIDDEN_NOT_CREATOR`)
- `404 Not Found` (`ROOM_NOT_FOUND`)
- `409 Conflict` (`NOT_ENOUGH_PLAYERS`, `TOO_MANY_PLAYERS`, `ROOM_ALREADY_STARTED`)

---

## 5. Спецификация WebSocket (Real-Time события)

### 5.1. Установка соединения

Подключение возможно двумя способами:

1. **Прямое подключение к комнате по URL:**
   ```
   ws://localhost:8080/ws/rooms/{code}?telegramId={id}&displayName={name}
   ```
   Сразу после подключения сервер отправляет клиенту событие `room:state_sync`.

2. **Подключение к базовой точке с отправкой сообщения подписки:**
   - Подключение: `ws://localhost:8080/ws`
   - Отправка сообщения:
     ```json
     {
       "event": "lobby:subscribe",
       "data": {
         "code": "X7K9M2",
         "telegramId": "123456789",
         "displayName": "Иван"
       }
     }
     ```

### 5.2. Keep-Alive (Ping / Pong)
Для проверки активности соединения клиент может отправлять:
```json
{
  "event": "ping"
}
```
Сервер отвечает:
```json
{
  "event": "pong"
}
```

### 5.3. Серверные события WebSocket

Все серверные сообщения имеют структуру:
```json
{
  "event": "<event_name>",
  "timestamp": "2026-10-29T12:00:00.000Z",
  "data": { ... }
}
```

#### 1. `room:state_sync` (Синхронизация состояния)
Отправляется подключившемуся клиенту сразу после установления сессии:
```json
{
  "event": "room:state_sync",
  "timestamp": "2026-10-29T12:00:00.000Z",
  "data": {
    "id": "e4eaaaf2-d142-11e1-b3e4-080027620cdd",
    "code": "X7K9M2",
    "name": "Вечерняя партия",
    "creatorId": "123456789",
    "status": "LOBBY",
    "maxPlayers": 8,
    "currentPlayersCount": 2,
    "isReadyToStart": false,
    "players": [ ... ]
  }
}
```

#### 2. `room:player_joined` (Вход нового игрока)
Рассылается всем участникам при подключении нового игрока:
```json
{
  "event": "room:player_joined",
  "timestamp": "2026-10-29T12:01:05.000Z",
  "data": {
    "joinedPlayer": {
      "telegramId": "987654321",
      "username": "petr_petrov",
      "displayName": "Петр",
      "isCreator": false,
      "connectionStatus": "ONLINE",
      "joinedAt": "2026-10-29T12:01:05.000Z",
      "disconnectedAt": null
    },
    "room": {
      "code": "X7K9M2",
      "currentPlayersCount": 2,
      "isReadyToStart": false,
      "players": [ ... ]
    }
  }
}
```

#### 3. `room:player_left` (Выход игрока)
Рассылается при выходе игрока из комнаты:
```json
{
  "event": "room:player_left",
  "timestamp": "2026-10-29T12:05:00.000Z",
  "data": {
    "leftPlayerId": "987654321",
    "newCreatorId": null,
    "room": {
      "code": "X7K9M2",
      "currentPlayersCount": 1,
      "isReadyToStart": false,
      "players": [ ... ]
    }
  }
}
```

#### 4. `room:host_changed` (Смена хоста)
Рассылается участникам, если комнату покинул создатель:
```json
{
  "event": "room:host_changed",
  "timestamp": "2026-10-29T12:05:00.000Z",
  "data": {
    "previousCreatorId": "123456789",
    "newCreatorId": "987654321",
    "players": [ ... ]
  }
}
```

#### 5. `room:settings_updated` (Обновление настроек лобби)
Рассылается при смене `maxPlayers` создателем:
```json
{
  "event": "room:settings_updated",
  "timestamp": "2026-10-29T12:03:00.000Z",
  "data": {
    "maxPlayers": 10,
    "isReadyToStart": false,
    "room": { ... }
  }
}
```

#### 6. `room:player_connection_changed` (Изменение статуса соединения)
Рассылается при обрыве или восстановлении WebSocket-соединения игрока:
```json
{
  "event": "room:player_connection_changed",
  "timestamp": "2026-10-29T12:04:00.000Z",
  "data": {
    "telegramId": "987654321",
    "connectionStatus": "DISCONNECTED",
    "status": "DISCONNECTED"
  }
}
```
*(При восстановлении соединения статус принимает значение `"ONLINE"`).*

---

### 5.4. WebSocket STOMP протокол синхронизации лобби (`/ws-game`)

Для взаимодействия в реальном времени с поддержкой STOMP поверх WebSocket используется отдельный эндпоинт `/ws-game` с поддержкой SockJS fallback.

#### 5.4.1. Параметры брокера сообщений
- **Эндпоинт подключения:** `ws://localhost:8080/ws-game` (или HTTP с SockJS fallback).
- **Префикс клиентских сообщений (Application Prefix):** `/app`
- **Префиксы брокера подписок:** `/topic`, `/queue`
- **Префикс персональных очередей пользователя:** `/user`

#### 5.4.2. Клиентские команды (SEND)

##### 1. Подключение к лобби (`/app/room/{code}/join`)
Отправляется клиентом для входа в лобби комнаты:
- **Destination:** `/app/room/{code}/join`
- **Payload:**
```json
{
  "telegramId": "987654321",
  "username": "ivan_ivanov",
  "displayName": "Иван"
}
```
**Валидация и поведение:**
- Если комната заполнена (`currentPlayersCount >= maxPlayers`), отправляется ошибка с кодом `ROOM_FULL`.
- Если игра уже запущена (`status != LOBBY`), отправляется ошибка `ROOM_ALREADY_STARTED`.
- **Идемпотентное переподключение (Reconnection):** если игрок с указанным `telegramId` уже находится в комнате, дубликат не создаётся, статус переводится в `ONLINE`, сессия связывается с игроком, и всем рассылается актуальное состояние `ROOM_STATE`.

##### 2. Выход из лобби (`/app/room/{code}/leave`)
Отправляется клиентом для явного выхода из лобби:
- **Destination:** `/app/room/{code}/leave`
- **Payload:**
```json
{
  "telegramId": "987654321"
}
```
**Поведение:**
- Игрок удаляется из списка участников.
- Если выходящий игрок являлся создателем (хостом), права хоста немедленно передаются участнику с самым ранним временем подключения (`joinedAt`).
- Всем подписчикам `/topic/room/{code}` рассылается обновлённое событие `ROOM_STATE`.

##### 3. Запуск игры (`/app/room/{code}/start`)
Отправляется создателем для старта партии:
- **Destination:** `/app/room/{code}/start`
- **Payload:**
```json
{
  "telegramId": "123456789"
}
```
**Валидация и поведение:**
- Отправитель должен быть создателем комнаты (`creatorId == telegramId`), иначе возвращается ошибка `FORBIDDEN_NOT_CREATOR`.
- Количество участников проверяется по диапазону **от 4 до 12 человек**:
  - Менее 4 игроков: ошибка `NOT_ENOUGH_PLAYERS`.
  - Более 12 игроков: ошибка `TOO_MANY_PLAYERS`.
- При успешном старте статус комнаты переходит в `IN_PROGRESS`, и рассылается событие `ROOM_STATE`.

#### 5.4.3. События комнаты (Broadcasting Topics)

##### Топик состояния комнаты: `/topic/room/{code}`
Событие `ROOM_STATE` рассылается всем подключённым клиентам при любых изменениях состава комнаты (вход, выход, смена создателя, изменение статуса соединения, запуск игры):
```json
{
  "event": "ROOM_STATE",
  "type": "ROOM_STATE",
  "timestamp": "2026-10-29T12:00:00.000Z",
  "data": {
    "id": "e4eaaaf2-d142-11e1-b3e4-080027620cdd",
    "code": "X7K9M2",
    "inviteLink": "https://t.me/StayAwayGameBot/app?startapp=X7K9M2",
    "name": "Вечерняя партия",
    "creatorId": "123456789",
    "status": "LOBBY",
    "maxPlayers": 8,
    "currentPlayersCount": 4,
    "isReadyToStart": true,
    "players": [
      {
        "telegramId": "123456789",
        "username": "ivan_ivanov",
        "displayName": "Иван",
        "isCreator": true,
        "connectionStatus": "ONLINE",
        "joinedAt": "2026-10-29T12:00:00.000Z",
        "disconnectedAt": null
      }
    ],
    "createdAt": "2026-10-29T12:00:00.000Z"
  }
}
```

##### Топик ошибок: `/topic/room/{code}/errors` и `/user/queue/errors`
При возникновении ошибок обработки клиентских STOMP-команд сервер отправляет ответ с деталями ошибки:
```json
{
  "error": "ROOM_FULL",
  "message": "Комната заполнена",
  "roomCode": "X7K9M2",
  "timestamp": "2026-10-29T12:00:00.000Z"
}
```

#### 5.4.4. Обработка отключений и 5-минутный Grace Period хоста (ТЗ 4.2.1)
- При внезапном сетевом обрыве (`SessionDisconnectEvent`) статус игрока переходит в `DISCONNECTED` с фиксацией времени отключения `disconnectedAt`.
- **Удержание прав хоста:** если отключившийся игрок являлся создателем комнаты, права хоста **сохраняются за ним в течение 5 минут (300 секунд)**.
- Если хост возвращается в течение этого времени (через повторный join с тем же `telegramId`), статус обновляется до `ONLINE`, а таймер сбрасывается.
- Если хост не восстановил подключение по истечении 5 минут, фоновый шедулер автоматически передает права хоста участнику лобби с самым ранним временем подключения (`joinedAt`), и клиентам рассылается обновленный `ROOM_STATE`.

---

## 6. Игровая колода и стартовая раздача (Приложение А, ТЗ 4.2.2)

### 6.1. Реестр карт (Таблица А.3)
Полный реестр включает ровно **108 карт**, распределённых по типам:
- **«Нечто»:** 1 карта (№1, тип `EVENT`).
- **«Заражение!»:** 20 карт (№2–21, тип `EVENT`).
- **Карты событий (`EVENT`):** 67 карт (№22–88), включая действия («Огнемёт», «Анализ», «Топор», «Подозрение», «Виски», «Упорство», «Гляди по сторонам», «Меняемся местами!», «Сматывай удочки!», «Соблазн»), защиту («Страх», «Мне и здесь неплохо», «Нет уж, спасибо!», «Мимо!», «Никакого шашлыка!») и препятствия («Карантин», «Заколоченная дверь»).
- **Карты паники (`PANIC`):** 20 карт (№89–108, «Старые верёвки», «Раз, два…», «…Три, четыре…», «И это вы называете вечеринкой?», «Убирайся прочь!», «Забывчивость», «Цепная реакция», «Давай дружить?», «Свидание вслепую», «Чупс!», «Только между нами…», «Время признаний»).

### 6.2. Пороги допустимости карт по числу игроков ($N \in [4..12]$)

| Количество игроков ($N$) | Всего карт в партии | На руках игроков ($4 \times N$) | В общей колоде добора |
| :---: | :---: | :---: | :---: |
| **4** | 34 | 16 | 18 |
| **5** | 40 | 20 | 20 |
| **6** | 53 | 24 | 29 |
| **7** | 62 | 28 | 34 |
| **8** | 68 | 32 | 36 |
| **9** | 88 | 36 | 52 |
| **10** | 95 | 40 | 55 |
| **11** | 108 | 44 | 64 |
| **12** | 108 | 48 | 60 |

### 6.3. Инварианты стартовой раздачи
1. **Стартовый набор:** формируется строго по формуле: $1 \text{ карта «Нечто»} + (4 \times N - 1) \text{ случайных карт событий}$.
2. **Чистота стартовых рук:** карты паники (`PANIC`) и заражения (`INFECTION`) **гарантированно отсутствуют** на руках игроков при старте.
3. **Раздача:** перемешанный стартовый набор раздаётся ровно по 4 карты на руку каждому участнику. Ровно один игрок получает карту «Нечто».
4. **Колода добора:** формируется из всех оставшихся допустимых карт (включая все карты «Заражение!» и все карты «Паника» для данного $N$) и перемешивается.

---

## 7. Серверный сценарий запуска игровой партии (ТЗ 4.1.5, 4.2.4, 4.2.11)

### 7.1. Рассадка за столом и порядок ходов
- При старте список участников случайным образом перемешивается (`Random`).
- Каждому игроку присваивается уникальная позиция за столом: от `0` до `N - 1`.
- Направление передачи хода: **по часовой стрелке** (`TurnDirection.CLOCKWISE`).
- Первый ход партии принадлежит игроку на позиции `0` (`currentTurnIndex = 0`, `currentTurnPlayerId = player[0].telegramId`).
- Комната переходит в статус `IN_PROGRESS` (IN_GAME), подключение новых участников и изменение настроек блокируются. Повторный вызов старта возвращает ошибку `ROOM_ALREADY_STARTED` (HTTP 409).

### 7.2. Назначение ролей (п. 4.2.4 ТЗ)
- **`THE_THING` (Нечто):** назначается игроку, получившему при стартовой раздаче карту «Нечто» (ID 1). Ровно один игрок за столом.
- **`HUMAN` (Человек):** назначается остальным $N - 1$ игрокам.
- **`INFECTED` (Зараженный):** роль присваивается в ходе игры при получении карты «Заражение» от Нечто.

### 7.3. Разделение и фильтрация WebSocket-сообщений (п. 4.1.5, 4.2.11, 4.5.1)

#### 7.3.1. Публичное состояние `GAME_STATE` (`/topic/room/{code}`)
Транслируется всем участникам комнаты. **Строго не содержит информации о ролях и закрытых картах на руках игроков**:
```json
{
  "event": "GAME_STATE",
  "type": "GAME_STATE",
  "timestamp": "2026-11-20T12:00:00Z",
  "data": {
    "roomCode": "X7K9M2",
    "status": "IN_PROGRESS",
    "currentTurnIndex": 0,
    "currentTurnPlayerId": "123456789",
    "turnDirection": "CLOCKWISE",
    "deckCardsCount": 39,
    "discardCardsCount": 0,
    "players": [
      {
        "telegramId": "123456789",
        "username": "ivan_ivanov",
        "displayName": "Иван",
        "position": 0,
        "cardsCount": 4,
        "isAlive": true,
        "quarantineRounds": 0,
        "connectionStatus": "ONLINE"
      },
      {
        "telegramId": "987654321",
        "username": "petr_petrov",
        "displayName": "Петр",
        "position": 1,
        "cardsCount": 4,
        "isAlive": true,
        "quarantineRounds": 0,
        "connectionStatus": "ONLINE"
      }
    ]
  }
}
```

#### 7.3.2. Приватное состояние `PLAYER_PRIVATE_STATE` (`/user/queue/game`)
Отправляется персонально каждому игроку в его защищенную личную очередь по STOMP:
```json
{
  "event": "PLAYER_PRIVATE_STATE",
  "type": "PLAYER_PRIVATE_STATE",
  "timestamp": "2026-11-20T12:00:00Z",
  "data": {
    "roomCode": "X7K9M2",
    "telegramId": "123456789",
    "role": "THE_THING",
    "position": 0,
    "isMyTurn": true,
    "availableActions": [
      "DRAW_CARD"
    ],
    "cards": [
      {
        "id": 1,
        "name": "THE_THING",
        "type": "EVENT",
        "minPlayers": 4,
        "russianName": "Нечто",
        "subType": "Нечто"
      },
      {
        "id": 22,
        "name": "FLAMETHROWER",
        "type": "EVENT",
        "minPlayers": 4,
        "russianName": "Огнемёт",
        "subType": "Событие"
      },
      {
        "id": 30,
        "name": "AXE",
        "type": "EVENT",
        "minPlayers": 4,
        "russianName": "Топор",
        "subType": "Событие"
      },
      {
        "id": 32,
        "name": "SUSPICION",
        "type": "EVENT",
        "minPlayers": 4,
        "russianName": "Подозрение",
        "subType": "Событие"
      }
    ]
  }
}
```

---

## 8. Карты паники, выбытие, условия победы и 5-минутный реконнект (ТЗ 4.1.2.2, 4.2.5.5, 4.2.8, 4.2.9)

### 8.1. Разрешение карт паники (`/app/room/{code}/resolve-panic`)
При доборе карты паники (`CardType.PANIC`) карта сразу сбрасывается в стопку сброса.
- **Мгновенные эффекты:**
  - `OLD_ROPES` («Старые верёвки») — сбрасывает все Карантины.
  - `THREE_FOUR` («…Три, четыре…») — сбрасывает все Заколоченные двери.
  - `OOPS` («Чупс!») — раскрывает руку активного игрока всем участникам (`GAME_ACTION`).
  - `IS_THIS_A_PARTY` («И это вы называете вечеринкой?») — сбрасывает все препятствия и попарно меняет местами живых игроков в направлении хода.
- **Интерактивные эффекты** переводят партию в фазу `AWAITING_PANIC` (клиенты отправляют выбор в `/app/room/{code}/resolve-panic`):
  - `ONE_TWO` («Раз, два…») / `GET_OUT` («Убирайся прочь!») — передайте `targetTelegramId`.
  - `FORGETFULNESS` («Забывчивость») — передайте `cardIds` (до 3 карт для сброса и замены из колоды событий).
  - `BLIND_DATE` («Свидание вслепую») — передайте `cardId` (1 карта; после замены ход завершается).
  - `LETS_BE_FRIENDS` («Давай дружить?») — передайте `targetTelegramId` и `cardId` (переводит в `AWAITING_DEFENSE`).
  - `JUST_BETWEEN_US` («Только между нами…») — передайте `targetTelegramId` допустимого соседа (приватная доставка `GAME_ACTION`).
  - `CONFESSION_TIME` («Время признаний») — передайте `reveal: true | false` в порядке очереди `pendingPanicResponders`.
  - `CHAIN_REACTION` («Цепная реакция») — каждый свободный игрок из `pendingPanicResponders` передаёт `cardId`.

Ожидающий ответа игрок получает `PLAYER_PRIVATE_STATE.data.panicChoice` с полями `requestId`, `cardCode`, `validTargetIds`, `requiredCardsCount` и `deadlineMillis`. Клиент передаёт `requestId` вместе с выбором. Устаревший идентификатор отклоняется.

### 8.2. Выбытие и лимит 4 карт «Заражение!» (ТЗ 4.2.8)
- Если игрок с ролью `HUMAN` или `INFECTED` завершает фазу `PLAY_OR_DISCARD` (или оказывается с 4 картами на руке после обмена/эффектов) и все 4 карты — «Заражение!», он немедленно выбывает (`eliminationReason: "FOUR_INFECTIONS"`).
- На игрока «Нечто» (`THE_THING`) лимит 4 инфекций не распространяется.
- При любом выбытии (`FLAMETHROWER`, `FOUR_INFECTIONS`, `DISCONNECT_TIMEOUT`) карты руки и Карантин уходят в сброс, а выжившие игроки по обе стороны от выбывшего становятся прямыми соседями.

### 8.3. Условия победы и событие `GAME_OVER` (ТЗ 4.2.9)
Живое Нечто видит разрешение `DECLARE_NO_HUMANS` в личном состоянии. Клиент отправляет команду на `/app/room/{code}/declare-no-humans` с пустым JSON-объектом. Сервер использует игрока из STOMP-сессии и общие условия победы. Если условия не выполнены, партия продолжается, а отправитель получает личную ошибку.

После любого изменения статуса жизни или роли сервер проверяет 3 условия победы:
1. `THE_THING_ELIMINATED` (`winnerTeam: "HUMANS"`) — Нечто выбыло из игры.
2. `ALL_SURVIVORS_INFECTED` (`winnerTeam: "THE_THING_AND_INFECTED"`) — в живых остались только Нечто и Заражённые.
3. `THE_THING_LAST_SURVIVOR` (`winnerTeam: "THE_THING"`) — Нечто осталось единственным выжившим игроком.

При срабатывании партия и комната в БД переходят в статус `FINISHED`, фаза — `GAME_OVER`, а в `/topic/room/{code}` рассылается событие `GAME_OVER` с раскрытыми ролями:
```json
{
  "event": "GAME_OVER",
  "type": "GAME_OVER",
  "timestamp": "2026-12-08T19:00:00Z",
  "roomCode": "X7K9M2",
  "winnerTeam": "HUMANS",
  "victoryCondition": "THE_THING_ELIMINATED",
  "winnerPlayerIds": ["1001", "1003"],
  "revealedPlayers": [
    {
      "telegramId": "1001",
      "displayName": "Иван",
      "role": "HUMAN",
      "isAlive": true
    },
    {
      "telegramId": "1002",
      "displayName": "Пётр",
      "role": "THE_THING",
      "isAlive": false,
      "eliminationReason": "FLAMETHROWER"
    }
  ]
}
```

### 8.4. 5-минутный реконнект в активной партии (ТЗ 4.1.2.2)
- При обрыве соединения статус игрока меняется на `DISCONNECTED` с фиксацией `disconnectedAt`, при этом он сохраняет место, карты и роль в течение 5 минут (`300s`).
- Для возврата клиент подключается по STOMP/REST и отправляет `/app/room/{code}/reconnect` (либо выполняет повторный `join`). Сервер возвращает статус `ONLINE`, транслирует `GAME_STATE` и отправляет в `/user/queue/game` актуальный `PLAYER_PRIVATE_STATE`.
- Mini App сохраняет код последней комнаты для текущего Telegram ID. При открытии проверяет членство через REST, подписывается на публичный топик и личную очередь и отправляет `reconnect`. Игровые действия доступны после получения обоих снимков. Роль и карты восстанавливаются с сервера.
- Баннер считает пять минут от серверного `disconnectedAt`. После истечения окна решение о выбытии остаётся за сервером.
- Если игрок не вернулся за 5 минут, фоновый планировщик автоматически выводит его из партии с причиной `DISCONNECT_TIMEOUT` и проверяет условия победы.

---

## 9. Подтверждение действий, безопасность ошибок и показатели производительности (BE-11)

### 9.1. Подтверждение ожидающего действия (`/app/room/{code}/accept-action`)
Если на игрока применено действие с асинхронным окном защиты (`FLAMETHROWER`, `CHANGE_PLACES`, `RUN_AWAY`), он может немедленно подтвердить действие без ожидания 15-секундного таймаута:
- **Destination:** `/app/room/{code}/accept-action`
- **Payload:**
```json
{
  "telegramId": "123456789"
}
```
- **Доступные действия в `PLAYER_PRIVATE_STATE`:** `["DEFEND", "ACCEPT_ACTION"]`.

### 9.2. Приватная маршрутизация игровых ошибок (Zero Trust, п. 4.1.5 ТЗ)
- Ошибки игровой логики (`INVALID_GAME_ACTION`) **не транслируются** в публичный топик `/topic/room/{code}/errors`, а отправляются строго персонально отправителю в `/user/queue/errors`.
- Серверные логи не фиксируют секретную роль игрока-Нечто, состав рук или тексты закрытых игровых ошибок.

### 9.3. Результаты замеров производительности (раздел 6 ТЗ)
По результатам авто-бенчмарка `ResponseTimeBenchmarkTest` на 32 сквозных REST и STOMP операциях:
- **Количество операций:** 32 (требование ТЗ: $\ge 20$)
- **Доля операций быстрее 2000 мс:** 100.00% (32/32, требование ТЗ: $\ge 95\%$)
- **Задержки:** `min=1.50 ms`, `avg=3.61 ms`, `p50=2.21 ms`, `p95=9.23 ms`, `max=11.88 ms`.


