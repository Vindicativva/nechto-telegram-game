import { Client } from '@stomp/stompjs'
import { useCallback, useEffect, useRef, useState } from 'react'
import { WS_URL } from '../config'
import {
  parseSocketMessage, readCardReveal, readDefenseRequest, readExchangeRequest, readPrivateState, readTable,
} from '../lib/gameMessages'
import { applyRoomEvent } from '../lib/roomEventReducer'
import type { TelegramIdentity } from '../lib/telegram'
import type { CardReveal, DefenseRequest, ExchangeRequest, PrivateGameState, TableState, TurnCommand } from '../types/game'
import type { Room } from '../types/room'
import type { GameSocketConnectHeaders, RoomSubscription, RoomWsEvent } from '../types/ws'

export type SocketStatus = 'connecting' | 'open' | 'reconnecting' | 'error' | 'disconnected'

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
  expireDefense: (requestId: string) => void
  dismissReveal: (revealId: string) => void
  pendingCommand: boolean
  commandError?: string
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
  const [gameStarted, setGameStarted] = useState(initialRoom.status === 'IN_PROGRESS')
  const [table, setTable] = useState<TableState>()
  const [privateState, setPrivateState] = useState<PrivateGameState>()
  const [exchangeRequest, setExchangeRequest] = useState<ExchangeRequest>()
  const [defenseRequest, setDefenseRequest] = useState<DefenseRequest>()
  const [reveals, setReveals] = useState<CardReveal[]>([])
  const [pendingCommand, setPendingCommand] = useState(false)
  const [commandError, setCommandError] = useState<string>()
  const connectedClient = useRef<Client | null>(null)
  const activeDefense = useRef<DefenseRequest | undefined>(undefined)
  const pending = useRef<{ event: TurnCommand['event']; requestId?: string; timer: ReturnType<typeof setTimeout> } | null>(null)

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

      if (frame.event === 'GAME_STATE' || frame.event === 'game:state') {
        const next = readTable(frame.data, code)
        if (next) {
          setTable(next)
          setGameStarted(true)
          setExchangeRequest((current) => current?.fromPlayerId === next.activePlayerId &&
            (current.turnNumber === undefined || current.turnNumber === next.turnNumber) &&
            (next.phase === 'EXCHANGE' || next.phase === 'WAITING_FOR_EXCHANGE_REPLY') ? current : undefined)
          if (pending.current?.event === 'OFFER_EXCHANGE' &&
              (next.phase !== 'EXCHANGE' || next.activePlayerId !== identity.telegramId)) settleCommand()
        }
      } else if (frame.event === 'CARDS_REVEALED') {
        showReveal(readCardReveal(frame.data, code))
      } else if (frame.event === 'GAME_STARTED' || frame.event === 'room:game_started') {
        const eventCode = frame.data?.roomCode ?? frame.data?.code
        if (eventCode === undefined || eventCode === code) setGameStarted(true)
      } else if (frame.data) {
        if (frame.event === 'ROOM_STATE' && frame.data.code === code && frame.data.status === 'IN_PROGRESS') {
          setGameStarted(true)
        }
        setRoom((previous) => applyRoomEvent(previous, frame as RoomWsEvent))
      }
    }

    const client = new Client({
      brokerURL: `${WS_URL.replace(/\/$/, '')}/ws-game`,
      connectHeaders,
      reconnectDelay: RECONNECT_DELAY_MS,
      heartbeatIncoming: HEARTBEAT_MS,
      heartbeatOutgoing: HEARTBEAT_MS,
      onConnect: () => {
        if (disposed) return
        client.subscribe('/user/queue/game', (message) => {
          if (disposed) return
          const frame = parseSocketMessage(message.body)
          if (!frame || (frame.data?.roomCode !== undefined && frame.data.roomCode !== code)) return
          if (frame.event === 'PLAYER_PRIVATE_STATE' || frame.event === 'game:private_state') {
            const next = readPrivateState(frame.data, code, identity.telegramId)
            if (!next) return
            setPrivateState(next)
            setGameStarted(true)
            if (pending.current?.event === 'ACCEPT_EXCHANGE') setExchangeRequest(undefined)
            if (!pending.current?.requestId && pending.current?.event !== 'OFFER_EXCHANGE') settleCommand()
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
          } else if (frame.event === 'EXCHANGE_REQUESTED') {
            const offer = readExchangeRequest(frame.data, code, identity.telegramId)
            if (offer) setExchangeRequest(offer)
          } else if (frame.event === 'EXCHANGE_BLOCKED') {
            setExchangeRequest(undefined)
          } else if (frame.event === 'ERROR' && typeof frame.data?.message === 'string') {
            settleCommand(frame.data.message)
          }
        })
        client.subscribe('/user/queue/errors', ({ body }) => {
          if (disposed) return
          const error = parseSocketMessage(body)
          if (error?.event === 'ERROR' && typeof error.data?.message === 'string') {
            settleCommand(error.data.message)
          }
        })
        client.subscribe(destination, receiveRoomMessage)
        client.subscribe(`${destination}/game`, receiveRoomMessage)
        connectedClient.current = client
        setStatus('open')
      },
      onWebSocketClose: () => {
        if (disposed) return
        connectedClient.current = null
        activeDefense.current = undefined
        setStatus('reconnecting')
        setExchangeRequest(undefined)
        setDefenseRequest(undefined)
        setReveals([])
        setPrivateState((current) => current && { ...current, actions: [] })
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
    client.activate()
    return () => {
      disposed = true
      connectedClient.current = null
      activeDefense.current = undefined
      document.removeEventListener('visibilitychange', clearRevealsWhenHidden)
      if (pending.current) clearTimeout(pending.current.timer)
      pending.current = null
      void client.deactivate()
    }
  }, [code, identity.telegramId, identity.username, identity.displayName, initData, expireDefense])

  function sendCommand(command: TurnCommand) {
    const client = connectedClient.current
    if (!client?.connected || pending.current || command.data.roomCode !== code) return
    const requestId = 'requestId' in command.data ? command.data.requestId : undefined
    const defense = activeDefense.current
    if (requestId !== defense?.requestId || (defense && Date.now() >= defense.deadline)) return

    setCommandError(undefined)
    const timer = setTimeout(() => {
      pending.current = null
      setPendingCommand(false)
      setCommandError('Сервер не подтвердил действие. Проверьте состояние игры перед повтором.')
    }, COMMAND_TIMEOUT_MS)
    pending.current = { event: command.event, requestId, timer }
    setPendingCommand(true)

    try {
      client.publish({
        destination: `/app/room/${encodeURIComponent(code)}/game`,
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify(command),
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
