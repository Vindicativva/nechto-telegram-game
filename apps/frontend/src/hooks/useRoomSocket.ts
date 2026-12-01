import { Client } from '@stomp/stompjs'
import { useEffect, useState } from 'react'
import { WS_URL } from '../config'
import { parseSocketMessage, readPrivateState, readTable } from '../lib/gameMessages'
import { applyRoomEvent } from '../lib/roomEventReducer'
import type { TelegramIdentity } from '../lib/telegram'
import type { PrivateGameState, TableState } from '../types/game'
import type { Room } from '../types/room'
import type { GameSocketConnectHeaders, RoomSubscription, RoomWsEvent } from '../types/ws'

export type SocketStatus = 'connecting' | 'open' | 'reconnecting' | 'error' | 'disconnected'

const RECONNECT_DELAY_MS = 2_000
const HEARTBEAT_MS = 20_000

export interface UseGameSocketResult {
  room: Room
  status: SocketStatus
  gameStarted: boolean
  table?: TableState
  privateState?: PrivateGameState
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

  useEffect(() => {
    let disposed = false
    const connectHeaders: GameSocketConnectHeaders = {
      telegramId: identity.telegramId,
      'X-Telegram-Id': identity.telegramId,
      'X-Telegram-Display-Name': identity.displayName,
      ...(identity.username ? { 'X-Telegram-Username': identity.username } : {}),
      ...(initData ? { 'X-Telegram-Init-Data': initData } : {}),
    }

    const destination = roomDestination(code)

    function receiveRoomMessage(message: { body: string }) {
      if (disposed) return
      const frame = parseSocketMessage(message.body)
      if (!frame) return

      if (frame.event === 'GAME_STATE' || frame.event === 'game:state') {
        const next = readTable(frame.data, code)
        if (next) {
          setTable(next)
          setGameStarted(true)
        }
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
          if (frame?.event !== 'PLAYER_PRIVATE_STATE' && frame?.event !== 'game:private_state') return
          const next = readPrivateState(frame.data, code, identity.telegramId)
          if (next) {
            setPrivateState(next)
            setGameStarted(true)
          }
        })
        client.subscribe(destination, receiveRoomMessage)
        client.subscribe(`${destination}/game`, receiveRoomMessage)
        setStatus('open')
      },
      onWebSocketClose: () => {
        if (!disposed) setStatus('reconnecting')
      },
      onWebSocketError: () => {
        if (!disposed) setStatus('error')
      },
      onStompError: () => {
        if (!disposed) setStatus('error')
      },
    })

    client.activate()
    return () => {
      disposed = true
      void client.deactivate()
    }
  }, [code, identity.telegramId, identity.username, identity.displayName, initData])

  return { room, status, gameStarted, table, privateState }
}

/** @deprecated Use useGameSocket for new code. */
export function useRoomSocket(
  code: string,
  identity: TelegramIdentity,
  initialRoom: Room,
): UseGameSocketResult {
  return useGameSocket({ code, identity, initialRoom })
}
