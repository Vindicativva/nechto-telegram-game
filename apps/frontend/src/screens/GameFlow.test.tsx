import { act, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import type { Room } from '../types/room'
import type { TurnCommand, TurnPhase } from '../types/game'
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

  commands(): TurnCommand[] {
    return this.send.mock.calls.flatMap(([frame]) => {
      if (!frame.startsWith('SEND\n')) return []
      expect(frame).toContain('destination:/app/room/X7K9M2/game\n')
      return [JSON.parse(frame.split('\n\n')[1].slice(0, -1))]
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

it('runs the three phases and delivers exchange hands only through the personal subscriptions', async () => {
  vi.stubGlobal('WebSocket', TestSocket)
  const user = userEvent.setup()
  const makePlayer = (telegramId: string, displayName: string) => (
    <LobbyScreen initialRoom={room} identity={{ telegramId, displayName, username: null }} onLeave={vi.fn()} />
  )
  const alice = within(render(makePlayer('1', 'Анна')).container)
  const bob = within(render(makePlayer('2', 'Борис')).container)
  const spectator = within(render(makePlayer('4', 'Глеб')).container)
  await waitFor(() => expect(TestSocket.instances).toHaveLength(3))

  const [aliceSocket, bobSocket, spectatorSocket] = TestSocket.instances
  const topic = '/topic/room/X7K9M2/game'
  const personal = '/user/queue/game'
  const serverCard = (cardId: string, code: string, title: string) => ({
    cardId, code, title, type: 'ACTION', canPlay: true, canDiscard: true, canExchange: true,
  })
  const infection = serverCard('infection', 'INFECTION', 'Заражение!')
  const flame = serverCard('flame', 'FLAMETHROWER', 'Огнемёт')
  const allPlayerCard = serverCard('swap', 'SEDUCTION', 'Соблазн')
  const outgoing = serverCard('outgoing', 'WHISKEY', 'Карта Анны')
  const incoming = serverCard('incoming', 'AXE', 'Карта Бориса')
  const aliceCards = [infection, allPlayerCard, outgoing, serverCard('suspicion', 'SUSPICION', 'Подозрение')]
  const bobCards = [incoming, serverCard('thing', 'THE_THING', 'Нечто'), ...aliceCards.slice(2).map((card) => ({
    ...card, cardId: `bob-${card.cardId}`, title: `Другая карта ${card.cardId}`,
  }))]

  function broadcastTable(phase: TurnPhase, activePlayerId = '1') {
    for (const socket of TestSocket.instances) {
      socket.receive(topic, 'GAME_STATE', {
        roomCode: room.code,
        turnInfo: { activePlayerId, direction: 'CLOCKWISE', currentPhase: phase, turnNumber: activePlayerId === '1' ? 1 : 2 },
        tableInfo: {
          deckCardsCount: 20, discardPileCardsCount: 0,
          activeObstacles: { barredDoors: [{ seatA: 0, seatB: 5 }], quarantinedSeats: [2] },
        },
        players: ['Анна', 'Борис', 'Вера', 'Глеб', 'Ольга', 'Илья'].map((displayName, seatIndex) => ({
          telegramId: String(seatIndex + 1), displayName, seatIndex, isAlive: true,
        })),
      })
    }
  }

  act(() => {
    for (const socket of TestSocket.instances) socket.connect()
    broadcastTable('DRAW_CARD')
    aliceSocket.receive(personal, 'PLAYER_PRIVATE_STATE', {
      telegramId: '1', role: 'INFECTED', hand: aliceCards, availableActions: [{ type: 'DRAW_CARD' }],
    })
    bobSocket.receive(personal, 'PLAYER_PRIVATE_STATE', {
      telegramId: '2', role: 'THE_THING', hand: bobCards, availableActions: [],
    })
  })
  const drawButton = alice.getByRole('button', { name: 'Взять карту' })
  expect(bob.getByRole('button', { name: 'Взять карту' })).toBeDisabled()
  await user.dblClick(drawButton)
  expect(aliceSocket.commands()).toEqual([{ event: 'DRAW_CARD', data: { roomCode: room.code } }])

  act(() => {
    broadcastTable('PLAY_OR_DISCARD')
    aliceSocket.receive(personal, 'PLAYER_PRIVATE_STATE', {
      telegramId: '1', role: 'INFECTED', hand: [...aliceCards, flame],
      availableActions: [
        { type: 'PLAY_CARD', validTargetPlayerIds: ['2', '3', '4', '5', '6'] },
        { type: 'DISCARD_CARD' },
      ],
    })
  })
  await user.click(alice.getByRole('button', { name: 'Показать роль и карты' }))
  expect(alice.getByText('5 на руке')).toBeInTheDocument()
  await user.click(alice.getByRole('button', { name: 'Выбрать карту: Заражение!' }))
  expect(alice.getByRole('button', { name: 'Сбросить' })).toBeDisabled()
  expect(alice.getByRole('button', { name: 'Сыграть' })).toBeDisabled()

  await user.click(alice.getByRole('button', { name: 'Выбрать карту: Соблазн' }))
  expect(alice.getByRole('button', { name: 'Выбрать цель: Глеб' })).toBeInTheDocument()
  await user.click(alice.getByRole('button', { name: 'Выбрать карту: Огнемёт' }))
  expect(alice.getAllByRole('button', { name: /^Выбрать цель:/ })).toHaveLength(1)
  expect(alice.getByRole('button', { name: 'Сыграть' })).toBeDisabled()
  await user.click(alice.getByRole('button', { name: 'Выбрать цель: Борис' }))
  await user.click(alice.getByRole('button', { name: 'Сыграть' }))
  expect(aliceSocket.commands().at(-1)).toEqual({
    event: 'PLAY_CARD', data: { roomCode: room.code, cardId: 'flame', targetPlayerId: '2' },
  })

  act(() => {
    aliceSocket.receive(personal, 'PLAYER_PRIVATE_STATE', {
      telegramId: '1', role: 'INFECTED', hand: aliceCards,
      availableActions: [{ type: 'OFFER_EXCHANGE', validCardIds: ['outgoing'], validTargetPlayerIds: ['2'] }],
    })
    broadcastTable('EXCHANGE')
  })
  expect(alice.getByText('4 на руке')).toBeInTheDocument()
  await user.click(alice.getByRole('button', { name: 'Выбрать карту: Карта Анны' }))
  await user.click(alice.getByRole('button', { name: 'Предложить обмен' }))
  expect(aliceSocket.commands().at(-1)).toEqual({
    event: 'OFFER_EXCHANGE', data: { roomCode: room.code, cardId: 'outgoing', targetPlayerId: '2' },
  })

  const offer = { fromPlayerId: '1', targetPlayerId: '2', turnNumber: 1 }
  act(() => {
    bobSocket.receive(personal, 'EXCHANGE_REQUESTED', offer)
    spectatorSocket.receive(topic, 'EXCHANGE_REQUESTED', offer)
    broadcastTable('WAITING_FOR_EXCHANGE_REPLY')
  })
  expect(spectator.queryByRole('button', { name: 'Принять обмен' })).not.toBeInTheDocument()
  await user.click(bob.getByRole('button', { name: 'Показать роль и карты' }))
  await user.click(bob.getByRole('button', { name: 'Выбрать карту: Нечто' }))
  expect(bob.getByRole('button', { name: 'Принять обмен' })).toBeDisabled()
  await user.click(bob.getByRole('button', { name: 'Выбрать карту: Карта Бориса' }))
  await user.click(bob.getByRole('button', { name: 'Принять обмен' }))
  expect(bobSocket.commands()).toEqual([{
    event: 'ACCEPT_EXCHANGE', data: { roomCode: room.code, cardId: 'incoming' },
  }])
  expect(bob.getByRole('heading', { name: 'Карта Бориса' })).toBeInTheDocument()

  act(() => {
    aliceSocket.receive(personal, 'PLAYER_PRIVATE_STATE', {
      telegramId: '1', role: 'INFECTED', hand: aliceCards.map((card) => card === outgoing ? incoming : card),
    })
    bobSocket.receive(personal, 'PLAYER_PRIVATE_STATE', {
      telegramId: '2', role: 'THE_THING', hand: bobCards.map((card) => card === incoming ? outgoing : card),
      availableActions: [{ type: 'DRAW_CARD' }],
    })
    broadcastTable('DRAW_CARD', '2')
  })
  expect(alice.getByRole('heading', { name: 'Карта Бориса' })).toBeInTheDocument()
  expect(bob.getByRole('heading', { name: 'Карта Анны' })).toBeInTheDocument()
  expect(bob.getByRole('button', { name: 'Взять карту' })).toBeEnabled()
  expect(spectator.queryByRole('heading', { name: /Карта (Бориса|Анны)/ })).not.toBeInTheDocument()

  act(() => {
    broadcastTable('PLAY_OR_DISCARD', '2')
    bobSocket.receive(personal, 'PLAYER_PRIVATE_STATE', {
      telegramId: '2', role: 'THE_THING', hand: [...bobCards, flame],
      availableActions: [{ type: 'DISCARD_CARD', validCardIds: ['thing', 'flame'] }],
    })
  })
  await user.click(bob.getByRole('button', { name: 'Выбрать карту: Нечто' }))
  expect(bob.getByRole('button', { name: 'Сбросить' })).toBeDisabled()
  await user.click(bob.getByRole('button', { name: 'Выбрать карту: Огнемёт' }))
  await user.click(bob.getByRole('button', { name: 'Сбросить' }))
  expect(bobSocket.commands().at(-1)).toEqual({
    event: 'DISCARD_CARD', data: { roomCode: room.code, cardId: 'flame' },
  })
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
