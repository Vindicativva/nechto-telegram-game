import { useEffect, useState } from 'react'
import { getErrorMessage } from '../api/errors'
import { leaveRoom, startGame } from '../api/rooms'
import { Button } from '../components/Button'
import { ErrorBanner } from '../components/ErrorBanner'
import { ParticipantList } from '../components/ParticipantList'
import { RoomCodeBadge } from '../components/RoomCodeBadge'
import { useGameSocket } from '../hooks/useRoomSocket'
import { setClosingConfirmation, type TelegramIdentity } from '../lib/telegram'
import { MIN_PLAYERS, type Room } from '../types/room'
import { GameScreen } from './GameScreen'
import { GameResultScreen } from './GameResultScreen'

interface LobbyScreenProps {
  identity: TelegramIdentity
  initialRoom: Room
  initData?: string
  onLeave: () => void
}

const CONNECTION_LABEL = {
  connecting: 'Подключение…',
  open: 'На связи',
  reconnecting: 'Переподключение…',
  syncing: 'Получаем состояние партии…',
  error: 'Ошибка сети. Повторное подключение…',
  disconnected: 'Нет соединения',
}

export function LobbyScreen({ identity, initialRoom, initData, onLeave }: LobbyScreenProps) {
  const {
    room, status, gameStarted, table, privateState, exchangeRequest, defenseRequest, reveal,
    expireDefense, dismissReveal, pendingCommand, commandError, sendCommand,
    result, panicPlayed, dismissPanic, eliminated,
    disconnectedAt, recoveryError, retryRecovery,
  } = useGameSocket({ code: initialRoom.code, identity, initialRoom, initData })
  const [isLeaving, setIsLeaving] = useState(false)
  const [isStarting, setIsStarting] = useState(false)
  const [startAccepted, setStartAccepted] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const isHost = room.creatorId === identity.telegramId
  const canStart = isHost && room.status === 'LOBBY' && room.currentPlayersCount >= MIN_PLAYERS &&
    status === 'open' && !isLeaving && !isStarting

  const confirmClosing = (gameStarted || startAccepted) && !result &&
    table?.phase !== 'GAME_OVER' && room.status !== 'FINISHED'
  useEffect(() => {
    if (!confirmClosing) return
    setClosingConfirmation(true)
    return () => setClosingConfirmation(false)
  }, [confirmClosing])

  const handleStart = () => {
    if (!canStart) return
    setError(null)
    setIsStarting(true)
    startGame(identity, room.code)
      .then(() => setStartAccepted(true))
      .catch((startError: unknown) => setError(getErrorMessage(startError)))
      .finally(() => setIsStarting(false))
  }

  const handleLeave = () => {
    if (isLeaving || isStarting) return
    setError(null)
    setIsLeaving(true)
    leaveRoom(identity, room.code)
      .then(onLeave)
      .catch((leaveError: unknown) => setError(getErrorMessage(leaveError)))
      .finally(() => setIsLeaving(false))
  }

  if (result) {
    return <GameResultScreen result={result} playerId={identity.telegramId} leaving={isLeaving} error={error} onExit={handleLeave} />
  }
  if (gameStarted || startAccepted) {
    const ownOfflineAt = room.players.find((player) => player.telegramId === identity.telegramId)?.disconnectedAt
    const serverTime = ownOfflineAt ? Date.parse(ownOfflineAt) : NaN
    return (
      <GameScreen
        roomCode={room.code}
        roomName={room.name}
        playerId={identity.telegramId}
        connectionLabel={CONNECTION_LABEL[status]}
        table={table}
        privateState={privateState}
        connected={status === 'open'}
        exchangeRequest={exchangeRequest}
        defenseRequest={defenseRequest}
        reveal={reveal}
        expireDefense={expireDefense}
        dismissReveal={dismissReveal}
        pendingCommand={pendingCommand}
        commandError={commandError}
        sendCommand={sendCommand}
        panicPlayed={panicPlayed}
        dismissPanic={dismissPanic}
        eliminated={eliminated}
        disconnectedAt={Number.isFinite(serverTime) ? serverTime : disconnectedAt}
        recoveryError={recoveryError}
        retryRecovery={retryRecovery}
        exitRecovery={onLeave}
      />
    )
  }

  return (
    <main className="screen">
      <h1 className="title title-small">{room.name}</h1>

      <RoomCodeBadge code={room.code} inviteLink={room.inviteLink} />

      <p className="connection-status">{CONNECTION_LABEL[status]}</p>

      <div className="participants-header">
        <span>Участники</span>
        <span>
          {room.currentPlayersCount} / {room.maxPlayers}
        </span>
      </div>

      <ParticipantList players={room.players} currentTelegramId={identity.telegramId} />

      {error && <ErrorBanner message={error} onDismiss={() => setError(null)} />}

      <div className="actions">
        {isHost && (
          <Button
            type="button"
            variant="primary"
            disabled={!canStart}
            isLoading={isStarting}
            onClick={handleStart}
            title={room.currentPlayersCount < MIN_PLAYERS ? 'Для начала игры нужно минимум 4 игрока' : undefined}
          >
            Начать игру
          </Button>
        )}
        <Button variant="ghost" onClick={handleLeave} isLoading={isLeaving} disabled={isStarting}>
          Покинуть комнату
        </Button>
      </div>
    </main>
  )
}
