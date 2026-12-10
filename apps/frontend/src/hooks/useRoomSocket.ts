import { Client } from '@stomp/stompjs'
import { useCallback, useEffect, useRef, useState } from 'react'
import { WS_URL } from '../config'
import { getErrorMessage, readApiError } from '../api/errors'
import { encodeGameCommand } from '../lib/gameCommands'
import {
  parseSocketMessage, readCardReveal, readCommandError, readDefenseRequest, readExchangeRequest, readGameResult,
  readPanicPlayed, readPanicReveal, readPrivateState, readTable,
} from '../lib/gameMessages'
import { applyRoomEvent } from '../lib/roomEventReducer'
import { hapticNotification, type TelegramIdentity } from '../lib/telegram'
import type { CardFace, CardReveal, DefenseRequest, ExchangeRequest, GamePlayer, GameResult, PrivateGameState, TableState, TurnCommand } from '../types/game'
import type { Room } from '../types/room'
import type { GameSocketConnectHeaders, RoomSubscription, RoomWsEvent } from '../types/ws'

export type SocketStatus = 'connecting' | 'open' | 'reconnecting' | 'syncing' | 'error' | 'disconnected'

const RECONNECT_DELAY_MS = 2_000
const HEARTBEAT_MS = 20_000
const COMMAND_TIMEOUT_MS = 8_000

export interface UseGameSocketResult {
  room: Room
  status: SocketStatus
  gameStarted: boolean
  table?: TableState
  privateState?: PrivateGameState
  exchangeRequest?: ExchangeRequest
  defenseRequest?: DefenseRequest
  reveal?: CardReveal
  result?: GameResult
  panicPlayed?: CardFace
  eliminated: GamePlayer[]
  dismissPanic: () => void
  expireDefense: (requestId: string) => void
  dismissReveal: (revealId: string) => void
  pendingCommand: boolean
  commandError?: string
  disconnectedAt?: number
  recoveryError?: string
  retryRecovery: () => void
  sendCommand: (command: TurnCommand) => void
}

export interface UseGameSocketOptions {
  code: string
  identity: TelegramIdentity
  initialRoom: Room
  /** Signed Telegram initData. The backend must validate it before trusting headers. */
  initData?: string
}

function roomDestination(code: string): RoomSubscription['destination'] {
  return `/topic/room/${encodeURIComponent(code)}`
}

/** Owns the subscriptions for the lifetime of the room, including the transition to the table. */
export function useGameSocket({
  code,
  identity,
  initialRoom,
  initData,
}: UseGameSocketOptions): UseGameSocketResult {
  const [room, setRoom] = useState(initialRoom)
  const [status, setStatus] = useState<SocketStatus>('connecting')
  const [gameStarted, setGameStarted] = useState(initialRoom.status === 'IN_PROGRESS' || initialRoom.status === 'FINISHED')
  const [table, setTable] = useState<TableState>()
  const [privateState, setPrivateState] = useState<PrivateGameState>()
  const [exchangeRequest, setExchangeRequest] = useState<ExchangeRequest>()
  const [defenseRequest, setDefenseRequest] = useState<DefenseRequest>()
  const [reveals, setReveals] = useState<CardReveal[]>([])
  const [result, setResult] = useState<GameResult>()
  const [panicPlayed, setPanicPlayed] = useState<CardFace>()
  const [eliminated, setEliminated] = useState<GamePlayer[]>([])
  const [pendingCommand, setPendingCommand] = useState(false)
  const [commandError, setCommandError] = useState<string>()
  const [recoveryError, setRecoveryError] = useState<string>()
  const [disconnectedAt, setDisconnectedAt] = useState<number>()
  const retry = useRef<(() => void) | undefined>(undefined)
  const connectedClient = useRef<Client | null>(null)
  const activeDefense = useRef<DefenseRequest | undefined>(undefined)
  const pending = useRef<{ event: TurnCommand['event']; requestId?: string; panicId?: string; timer: ReturnType<typeof setTimeout> } | null>(null)
  const latestTable = useRef<TableState | undefined>(undefined)
  const finished = useRef(false)

  const expireDefense = useCallback((requestId: string) => {
    if (activeDefense.current?.requestId !== requestId) return
    activeDefense.current = undefined
    setDefenseRequest(undefined)
  }, [])

  const dismissReveal = useCallback((revealId: string) => {
    setReveals((current) => current.filter((reveal) => reveal.revealId !== revealId))
  }, [])

  useEffect(() => {
    let disposed = false
    let activeGame = initialRoom.status === 'IN_PROGRESS' || initialRoom.status === 'FINISHED'
    let recovery: { table: boolean; hand: boolean } | undefined
    let recoveryTimer: ReturnType<typeof setTimeout> | undefined
    const seenReveals = new Set<string>()
    const resolvedDefenses = new Set<string>()
    const connectHeaders: GameSocketConnectHeaders = {
      telegramId: identity.telegramId,
      'X-Telegram-Id': identity.telegramId,
      'X-Telegram-Display-Name': identity.displayName,
      ...(identity.username ? { 'X-Telegram-Username': identity.username } : {}),
      ...(initData ? { 'X-Telegram-Init-Data': initData } : {}),
    }

    const destination = roomDestination(code)

    function settleCommand(error?: string) {
      if (!pending.current) return
      clearTimeout(pending.current.timer)
      pending.current = null
      setPendingCommand(false)
      setCommandError(error)
      if (!error) hapticNotification('success')
    }

    function completeRecovery() {
      if (!recovery) return
      clearTimeout(recoveryTimer)
      recovery = undefined
      setRecoveryError(undefined)
      setDisconnectedAt(undefined)
      setCommandError(undefined)
      connectedClient.current = client
      setStatus('open')
      hapticNotification('success')
    }

    function receiveResult(result: GameResult | undefined) {
      if (!result || finished.current) return
      finished.current = true
      setGameStarted(true)
      setResult(result)
      setPrivateState(undefined)
      setReveals([])
      setPanicPlayed(undefined)
      if (activeDefense.current) expireDefense(activeDefense.current.requestId)
      completeRecovery()
      settleCommand()
    }

    function showReveal(reveal: CardReveal | undefined) {
      if (!reveal || seenReveals.has(reveal.revealId) || document.visibilityState === 'hidden') return
      seenReveals.add(reveal.revealId)
      setReveals((current) => [...current, reveal])
    }

    function clearRevealsWhenHidden() {
      if (document.visibilityState === 'hidden') setReveals([])
    }

    function receiveRoomMessage(message: { body: string }) {
      if (disposed) return
      const frame = parseSocketMessage(message.body)
      if (!frame) return

      if (frame.event === 'GAME_OVER') {
        receiveResult(readGameResult(frame.data, code))
      } else if (finished.current) {
        return
      } else if (frame.event === 'GAME_STATE' || frame.event === 'game:state') {
        const next = readTable(frame.data, code)
        if (next) {
          const previous = latestTable.current
          if (previous) {
            const newlyEliminated = next.players.filter((player) => !player.isAlive &&
              previous.players.some(({ telegramId, isAlive }) => telegramId === player.telegramId && isAlive))
            if (newlyEliminated.length) setEliminated(newlyEliminated)
          }
          latestTable.current = next
          activeGame = true
          setTable(next)
          setGameStarted(true)
          if (recovery) {
            recovery.table = true
            if (recovery.hand && next.phase !== 'GAME_OVER') completeRecovery()
          }
          setExchangeRequest((current) => current?.fromPlayerId === next.activePlayerId &&
            (current.turnNumber === undefined || current.turnNumber === next.turnNumber) &&
            (next.phase === 'EXCHANGE' || next.phase === 'WAITING_FOR_EXCHANGE_REPLY') ? current : undefined)
          if (pending.current?.event === 'OFFER_EXCHANGE' &&
              (next.phase !== 'EXCHANGE' || next.activePlayerId !== identity.telegramId)) settleCommand()
        }
      } else if (frame.event === 'CARDS_REVEALED') {
        showReveal(readCardReveal(frame.data, code))
      } else if (frame.event === 'GAME_ACTION') {
        const panic = readPanicPlayed(frame.data, code)
        if (panic) setPanicPlayed(panic)
        showReveal(readPanicReveal(frame.data, code))
      } else if (frame.event === 'GAME_STARTED' || frame.event === 'room:game_started') {
        const eventCode = frame.data?.roomCode ?? frame.data?.code
        if (eventCode === undefined || eventCode === code) {
          activeGame = true
          setGameStarted(true)
        }
      } else if (frame.data) {
        if (frame.event === 'ROOM_STATE' && frame.data.code === code && frame.data.status === 'IN_PROGRESS') {
          activeGame = true
          setGameStarted(true)
        }
        setRoom((previous) => applyRoomEvent(previous, frame as RoomWsEvent))
      }
    }

    function requestRoomState() {
      if (disposed || !client.connected) return
      clearTimeout(recoveryTimer)
      if (activeGame && !finished.current) {
        recovery = { table: false, hand: false }
        connectedClient.current = null
        setStatus('syncing')
        setRecoveryError(undefined)
        recoveryTimer = setTimeout(() => {
          setRecoveryError('Сервер не прислал состояние партии. Попробуйте восстановить соединение ещё раз.')
        }, COMMAND_TIMEOUT_MS)
      } else {
        connectedClient.current = client
        setStatus('open')
      }
      try {
        client.publish({
          destination: `/app/room/${encodeURIComponent(code)}/reconnect`,
          headers: { 'content-type': 'application/json' },
          body: '{}',
        })
      } catch {
        client.forceDisconnect()
      }
    }

    const client = new Client({
      brokerURL: `${WS_URL.replace(/\/$/, '')}/ws-game`,
      connectHeaders,
      reconnectDelay: RECONNECT_DELAY_MS,
      connectionTimeout: COMMAND_TIMEOUT_MS,
      heartbeatIncoming: HEARTBEAT_MS,
      heartbeatOutgoing: HEARTBEAT_MS,
      onConnect: () => {
        if (disposed) return
        client.subscribe('/user/queue/game', (message) => {
          if (disposed || finished.current) return
          const frame = parseSocketMessage(message.body)
          if (!frame || (frame.data?.roomCode !== undefined && frame.data.roomCode !== code)) return
          if (frame.event === 'GAME_OVER') {
            receiveResult(readGameResult(frame.data, code))
          } else if (frame.event === 'PLAYER_PRIVATE_STATE' || frame.event === 'game:private_state') {
            const next = readPrivateState(frame.data, code, identity.telegramId)
            if (!next) return
            setPrivateState(next)
            activeGame = true
            setGameStarted(true)
            if (recovery) {
              recovery.hand = true
              if (recovery.table && latestTable.current?.phase !== 'GAME_OVER') completeRecovery()
            }
            if (pending.current?.event === 'ACCEPT_EXCHANGE') setExchangeRequest(undefined)
            const command = pending.current
            if (command && !command.requestId && command.event !== 'OFFER_EXCHANGE' &&
                command.event !== 'DECLARE_NO_HUMANS' &&
                (!command.panicId || command.panicId !== next.panicChoice?.requestId)) settleCommand()
          } else if (frame.event === 'DEFENSE_REQUIRED') {
            const request = readDefenseRequest(frame.data, code, identity.telegramId)
            if (!request || resolvedDefenses.has(request.requestId) ||
                activeDefense.current?.requestId === request.requestId) return
            settleCommand()
            setCommandError(undefined)
            activeDefense.current = request
            setDefenseRequest(request)
          } else if (frame.event === 'DEFENSE_RESOLVED' && typeof frame.data?.requestId === 'string') {
            const { requestId } = frame.data
            if (frame.data.roomCode !== code) return
            resolvedDefenses.add(requestId)
            expireDefense(requestId)
            if (pending.current?.requestId === requestId) settleCommand()
          } else if (frame.event === 'CARDS_REVEALED') {
            showReveal(readCardReveal(frame.data, code, identity.telegramId))
          } else if (frame.event === 'GAME_ACTION') {
            showReveal(readPanicReveal(frame.data, code, identity.telegramId))
          } else if (frame.event === 'EXCHANGE_REQUESTED') {
            const offer = readExchangeRequest(frame.data, code, identity.telegramId)
            if (offer) setExchangeRequest(offer)
          } else if (frame.event === 'EXCHANGE_BLOCKED') {
            setExchangeRequest(undefined)
          } else if (frame.event === 'ERROR' && typeof frame.data?.message === 'string') {
            settleCommand(getErrorMessage(readApiError(400, frame)))
          }
        })
        client.subscribe('/user/queue/errors', ({ body }) => {
          if (disposed) return
          const error = readCommandError(body)
          if (error && recovery) setRecoveryError(error)
          else if (error) settleCommand(error)
        })
        client.subscribe(destination, receiveRoomMessage)
        client.subscribe(`${destination}/game`, receiveRoomMessage)
        requestRoomState()
      },
      onWebSocketClose: () => {
        if (disposed) return
        connectedClient.current = null
        activeDefense.current = undefined
        clearTimeout(recoveryTimer)
        recovery = undefined
        setRecoveryError(undefined)
        setStatus('reconnecting')
        if (activeGame && !finished.current) {
          const now = Date.now()
          setDisconnectedAt((previous) => previous ?? now)
          hapticNotification('warning')
        }
        setExchangeRequest(undefined)
        setDefenseRequest(undefined)
        setReveals([])
        setPrivateState(undefined)
        settleCommand('Соединение прервалось. Ожидаем обновление игры.')
      },
      onWebSocketError: () => {
        if (!disposed) setStatus('error')
      },
      onStompError: () => {
        if (!disposed) setStatus('error')
      },
    })

    document.addEventListener('visibilitychange', clearRevealsWhenHidden)
    retry.current = requestRoomState
    client.activate()
    return () => {
      disposed = true
      connectedClient.current = null
      activeDefense.current = undefined
      clearTimeout(recoveryTimer)
      retry.current = undefined
      document.removeEventListener('visibilitychange', clearRevealsWhenHidden)
      if (pending.current) clearTimeout(pending.current.timer)
      pending.current = null
      void client.deactivate()
    }
  }, [code, identity.telegramId, identity.username, identity.displayName, initData, expireDefense, initialRoom.status])

  function sendCommand(command: TurnCommand) {
    const client = connectedClient.current
    if (!client?.connected || pending.current || finished.current || command.data.roomCode !== code) return
    const requestId = 'requestId' in command.data ? command.data.requestId : undefined
    const defense = activeDefense.current
    if (requestId !== defense?.requestId || (defense && Date.now() >= defense.deadline)) return
    const panicId = command.event === 'RESOLVE_PANIC' ? command.data.panicId : undefined
    const panicChoice = privateState?.panicChoice
    if (command.event === 'RESOLVE_PANIC' &&
        (table?.phase !== 'AWAITING_PANIC' || !panicChoice || panicId !== panicChoice.requestId ||
         Date.now() >= panicChoice.deadlineMillis)) return

    setCommandError(undefined)
    const timer = setTimeout(() => {
      pending.current = null
      setPendingCommand(false)
      setCommandError('Сервер не подтвердил действие. Проверьте состояние игры перед повтором.')
    }, COMMAND_TIMEOUT_MS)
    pending.current = { event: command.event, requestId, panicId, timer }
    setPendingCommand(true)

    try {
      client.publish({
        ...encodeGameCommand(command, latestTable.current?.nativeRoutes),
        headers: { 'content-type': 'application/json' },
      })
    } catch {
      clearTimeout(timer)
      pending.current = null
      setPendingCommand(false)
      setCommandError('Не удалось отправить действие. Проверьте соединение.')
    }
  }

  return {
    room, status, gameStarted, table, privateState, exchangeRequest,
    defenseRequest, reveal: reveals[0], expireDefense, dismissReveal, pendingCommand, commandError, sendCommand,
    result, panicPlayed, eliminated, dismissPanic: () => setPanicPlayed(undefined),
    disconnectedAt, recoveryError, retryRecovery: () => retry.current?.(),
  }
}

/** @deprecated Use useGameSocket for new code. */
export function useRoomSocket(
  code: string,
  identity: TelegramIdentity,
  initialRoom: Room,
): UseGameSocketResult {
  return useGameSocket({ code, identity, initialRoom })
}
