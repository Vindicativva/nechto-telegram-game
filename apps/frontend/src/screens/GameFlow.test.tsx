import { act, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import type { Room } from '../types/room'
import { LobbyScreen } from './LobbyScreen'

const term = String.fromCharCode(0)

class TestSocket {
  static instances: TestSocket[] = []
  readyState = 0
  onopen?: () => void
  onclose?: (event: CloseEvent) => void
  onmessage?: (event: { data: string }) => void
  send = vi.fn<(frame: string) => void>()

  constructor(publicUrl: string) {
    expect(publicUrl).toMatch(/\/ws-game$/)
    TestSocket.instances.push(this)
  }

  connect() {
    this.readyState = 1
    this.onopen?.()
    this.onmessage?.({ data: `CONNECTED\nversion:1.2\nheart-beat:0,0\n\n${term}` })
  }

  receive(destination: string, event: string, data: object) {
    const subscribe = this.send.mock.calls.find(([frame]) =>
      frame.startsWith('SUBSCRIBE\n') && frame.includes(`destination:${destination}\n`),
    )
    const subscription = subscribe?.[0].match(/^id:(.+)$/m)?.[1]
    if (!subscription) throw new Error(`No subscription for ${destination}`)
    this.onmessage?.({
      data: `MESSAGE\nsubscription:${subscription}\n\n${JSON.stringify({ event, data })}${term}`,
    })
  }

  close() {
    this.readyState = 3
    this.onclose?.(new CloseEvent('close'))
  }
}

afterEach(() => {
  vi.unstubAllGlobals()
  TestSocket.instances = []
})

const room: Room = {
  id: '1', code: 'X7K9M2', name: 'Тестовая партия', inviteLink: '', creatorId: '2',
  status: 'LOBBY', maxPlayers: 4, currentPlayersCount: 4, isReadyToStart: true, players: [],
  createdAt: '2026-11-20T12:00:00Z',
}

it('switches to the table and receives the hand on the same STOMP connection', async () => {
  vi.stubGlobal('WebSocket', TestSocket)
  const user = userEvent.setup()
  render(<LobbyScreen initialRoom={room} identity={{ telegramId: '1', displayName: 'Анна', username: null }} onLeave={vi.fn()} />)
  await waitFor(() => expect(TestSocket.instances).toHaveLength(1))
  const socket = TestSocket.instances[0]
  act(() => socket.connect())
  expect(socket.send.mock.calls[0][0]).toContain('telegramId:1\n')

  const privateState = {
    roomCode: room.code, telegramId: '1', role: 'THE_THING',
    cards: [
      { id: 1, name: 'THE_THING', type: 'EVENT', russianName: 'Нечто' },
      { id: 22, name: 'FLAMETHROWER', type: 'EVENT', russianName: 'Огнемёт' },
      { id: 30, name: 'AXE', type: 'EVENT', russianName: 'Топор' },
      { id: 32, name: 'SUSPICION', type: 'EVENT', russianName: 'Подозрение' },
    ],
  }
  const topic = '/topic/room/X7K9M2'
  act(() => {
    socket.receive(topic, 'PLAYER_PRIVATE_STATE', privateState)
    socket.receive('/user/queue/game', 'PLAYER_PRIVATE_STATE', { ...privateState, telegramId: '2' })
  })
  expect(screen.queryByText('Скрыта')).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Покинуть комнату' })).toBeInTheDocument()

  act(() => socket.receive(topic, 'GAME_STARTED', { roomCode: room.code }))
  expect(screen.getByText(/Ожидаем рассадку/)).toBeInTheDocument()

  act(() => {
    socket.receive('/user/queue/game', 'PLAYER_PRIVATE_STATE', privateState)
    socket.receive(topic, 'GAME_STATE', {
      roomCode: room.code, currentTurnPlayerId: '2', turnDirection: 'COUNTER_CLOCKWISE',
      deckCardsCount: 18, discardCardsCount: 0,
      players: ['Анна', 'Борис', 'Вероника', 'Глеб'].map((displayName, position) => ({
        telegramId: String(position + 1), displayName, position,
        isAlive: position !== 3, quarantineRounds: position === 2 ? 2 : 0,
      })),
    })
  })
  expect(screen.getByText('Ходит: Борис')).toBeInTheDocument()
  expect(screen.getByText('Против часовой стрелки')).toBeInTheDocument()
  expect(screen.getByText('Карантин')).toBeInTheDocument()
  expect(screen.getByText('Выбыл')).toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Взять карту' })).toBeDisabled()
  expect(screen.getByText('4 на руке')).toBeInTheDocument()
  expect(screen.queryByText('Нечто')).not.toBeInTheDocument()

  await user.click(screen.getByRole('button', { name: 'Показать роль и карты' }))
  expect(screen.getByRole('heading', { name: 'Огнемёт' })).toBeInTheDocument()
  expect(screen.getByText(/Выведите из игры соседа/)).toBeInTheDocument()
  await user.click(screen.getByRole('button', { name: 'Скрыть роль и карты' }))
  expect(screen.queryByText('Нечто')).not.toBeInTheDocument()
  expect(TestSocket.instances).toHaveLength(1)
})
