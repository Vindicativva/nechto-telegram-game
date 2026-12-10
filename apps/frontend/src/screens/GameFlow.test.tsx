import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeAll, expect, it, vi } from 'vitest'
import App from '../App'
import * as roomsApi from '../api/rooms'
import { getSavedRoom, saveRoom } from '../lib/roomSession'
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

  receive(destination: string, event: string, data: object, flat = false) {
    const subscribe = this.send.mock.calls.find(([frame]) =>
      frame.startsWith('SUBSCRIBE\n') && frame.includes(`destination:${destination}\n`),
    )
    const subscription = subscribe?.[0].match(/^id:(.+)$/m)?.[1]
    if (!subscription) throw new Error(`No subscription for ${destination}`)
    this.onmessage?.({
      data: `MESSAGE\nsubscription:${subscription}\n\n${JSON.stringify(flat ? { event, ...data } : { event, data })}${term}`,
    })
  }

  commands(): TurnCommand[] {
    return this.send.mock.calls.flatMap(([frame]) => {
      if (!frame.startsWith('SEND\n') || frame.includes('destination:/app/room/X7K9M2/reconnect\n')) return []
      expect(frame).toContain('destination:/app/room/X7K9M2/game\n')
      return [JSON.parse(frame.split('\n\n')[1].slice(0, -1))]
    })
  }

  sentTo(suffix: string): unknown[] {
    return this.send.mock.calls.flatMap(([frame]) =>
      frame.startsWith('SEND\n') && frame.includes(`destination:/app/room/X7K9M2/${suffix}\n`)
        ? [JSON.parse(frame.split('\n\n')[1].slice(0, -1))] : [],
    )
  }

  close() {
    this.readyState = 3
    this.onclose?.(new CloseEvent('close'))
  }
}

beforeAll(() => {
  // jsdom exposes the element without implementing the modal API.
  const dialog = HTMLDialogElement.prototype
  if (!dialog.showModal) dialog.showModal = function () { this.open = true }
  if (!dialog.close) dialog.close = function () { this.open = false }
})

afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  window.localStorage.clear()
  delete window.Telegram
  TestSocket.instances = []
})

it('reopens a saved party and enables actions only after both fresh snapshots', async () => {
  vi.stubGlobal('WebSocket', TestSocket)
  const enableClosingConfirmation = vi.fn()
  const disableClosingConfirmation = vi.fn()
  const notify = vi.fn()
  window.Telegram = { WebApp: {
    ready: vi.fn(), expand: vi.fn(),
    initDataUnsafe: { user: { id: 1, first_name: 'Анна' } },
    enableClosingConfirmation, disableClosingConfirmation,
    HapticFeedback: { notificationOccurred: notify },
  } }
  saveRoom('1', room.code)
  vi.spyOn(roomsApi, 'getRoom').mockResolvedValue({
    ...room, status: 'IN_PROGRESS',
    players: [{
      telegramId: '1', username: null, displayName: 'Анна', isCreator: false,
      joinedAt: '2026-12-10T10:00:00Z', connectionStatus: 'DISCONNECTED', disconnectedAt: new Date().toISOString(),
    }],
  })
  render(<App />)
  await waitFor(() => expect(TestSocket.instances).toHaveLength(1))
  expect(enableClosingConfirmation).toHaveBeenCalled()
  const socket = TestSocket.instances[0]
  act(() => socket.connect())
  expect(socket.sentTo('reconnect')).toEqual([{}])
  expect(screen.getByRole('region', { name: 'Переподключение' })).toBeInTheDocument()
  const nativeTable = {
    roomCode: room.code, currentTurnPlayerId: '1', turnDirection: 'CLOCKWISE', turnPhase: 'DRAW_CARD',
    deckCardsCount: 18, discardCardsCount: 0,
    players: snapshot().players.map((player) => ({
      ...player,
      connectionStatus: player.telegramId === '2' ? 'DISCONNECTED' : 'ONLINE',
      disconnectedAt: player.telegramId === '2' ? new Date(Date.now() - 45_000).toISOString() : undefined,
    })),
  }
  act(() => socket.receive(roomTopic, 'GAME_STATE', nativeTable))
  expect(screen.getByRole('button', { name: 'Взять карту' })).toBeDisabled()
  expect(screen.getByText(/04:1[456]/)).toBeInTheDocument()

  const hand = {
    roomCode: room.code, telegramId: '1', role: 'HUMAN', availableActions: ['DRAW_CARD'],
    cards: [22, 28, 30, 32].map((id) => ({ id, name: 'AXE', title: 'Топор', type: 'EVENT' })),
  }
  act(() => socket.receive(privateTopic, 'PLAYER_PRIVATE_STATE', { ...hand, telegramId: '2' }))
  expect(screen.getByRole('button', { name: 'Взять карту' })).toBeDisabled()
  act(() => socket.receive(privateTopic, 'PLAYER_PRIVATE_STATE', hand))
  expect(screen.getByRole('button', { name: 'Взять карту' })).toBeEnabled()
  expect(screen.getByText('4 на руке')).toBeInTheDocument()
  expect(notify).toHaveBeenCalledWith('success')

  act(() => socket.close())
  expect(screen.getByRole('button', { name: 'Взять карту' })).toBeDisabled()
  expect(screen.queryByText('4 на руке')).not.toBeInTheDocument()
  expect(notify).toHaveBeenCalledWith('warning')
  await waitFor(() => expect(TestSocket.instances).toHaveLength(2), { timeout: 3000 })
  const second = TestSocket.instances[1]
  act(() => second.connect())
  expect(second.sentTo('reconnect')).toEqual([{}])
  act(() => second.receive(privateTopic, 'PLAYER_PRIVATE_STATE', hand))
  expect(screen.getByRole('button', { name: 'Взять карту' })).toBeDisabled()
  act(() => second.receive(roomTopic, 'GAME_STATE', {
    ...nativeTable, players: nativeTable.players.map((player) => ({ ...player, connectionStatus: 'ONLINE' })),
  }))
  expect(screen.getByRole('button', { name: 'Взять карту' })).toBeEnabled()
  expect(screen.queryByRole('region', { name: 'Переподключение' })).not.toBeInTheDocument()

  act(() => second.receive(privateTopic, 'GAME_OVER', {
    roomCode: room.code, winnerTeam: 'HUMANS', victoryCondition: 'THE_THING_ELIMINATED',
    winnerPlayerIds: ['1'], revealedPlayers: [{ telegramId: '1', displayName: 'Анна', role: 'HUMAN', isAlive: true }],
  }))
  expect(screen.getByRole('heading', { name: 'Победили люди' })).toBeInTheDocument()
  expect(disableClosingConfirmation).toHaveBeenCalled()

  vi.spyOn(roomsApi, 'leaveRoom').mockResolvedValue(room)
  await userEvent.setup().click(screen.getByRole('button', { name: 'Выйти из партии' }))
  expect(screen.getByRole('button', { name: 'Создать комнату' })).toBeInTheDocument()
  expect(getSavedRoom('1')).toBeUndefined()
})

const roomTopic = '/topic/room/X7K9M2/game'
const privateTopic = '/user/queue/game'

function snapshot(names = ['Анна', 'Борис', 'Вера', 'Глеб']) {
  return {
    roomCode: room.code,
    turnInfo: { activePlayerId: '2', direction: 'CLOCKWISE', currentPhase: 'PLAY_OR_DISCARD' },
    tableInfo: {
      deckCardsCount: 18, discardPileCardsCount: 0,
      activeObstacles: { barredDoors: [{ seatA: 0, seatB: 1 }], quarantinedSeats: [{ seatIndex: 2, remainingTurns: 2 }] },
    },
    players: names.map((displayName, seatIndex) => ({
      telegramId: String(['Анна', 'Борис', 'Вера', 'Глеб'].indexOf(displayName) + 1),
      displayName, seatIndex, isAlive: true,
    })),
  }
}

async function joinTestTable() {
  vi.stubGlobal('WebSocket', TestSocket)
  render(<LobbyScreen initialRoom={room} identity={{ telegramId: '1', displayName: 'Анна', username: null }} onLeave={vi.fn()} />)
  await waitFor(() => expect(TestSocket.instances).toHaveLength(1))
  const socket = TestSocket.instances[0]
  act(() => {
    socket.connect()
    socket.receive(roomTopic, 'GAME_STATE', snapshot())
  })
  return socket
}

it('shows defenses only to the target, submits one response, and expires an unanswered request', async () => {
  const socket = await joinTestTable()
  const user = userEvent.setup()
  const hand = {
    telegramId: '1', role: 'HUMAN',
    hand: [
      { cardId: 'shield', code: 'NO_BARBECUE', title: 'Никакого шашлыка!', type: 'DEFENSE' },
      { cardId: 'fear', code: 'FEAR', title: 'Страх', type: 'DEFENSE' },
      { cardId: 'refuse', code: 'NO_THANKS', title: 'Нет уж, спасибо!', type: 'DEFENSE' },
    ],
  }
  const attack = {
    roomCode: room.code, requestId: 'attack-1', fromPlayerId: '2', targetPlayerId: '1',
    threat: 'FLAMETHROWER', deadlineAt: new Date(Date.now() + 20_000).toISOString(), timeoutSeconds: 20,
  }
  act(() => {
    socket.receive(privateTopic, 'PLAYER_PRIVATE_STATE', hand)
    socket.receive(roomTopic, 'DEFENSE_REQUIRED', attack)
    socket.receive(privateTopic, 'DEFENSE_REQUIRED', { ...attack, targetPlayerId: '4' })
  })
  expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument()

  act(() => socket.receive(privateTopic, 'DEFENSE_REQUIRED', attack))
  let dialog = within(screen.getByRole('alertdialog', { name: 'Реакция защиты' }))
  expect(dialog.getByText('Атака «Огнемётом»')).toBeInTheDocument()
  expect(dialog.getByRole('progressbar', { name: 'Время на защиту' })).toBeInTheDocument()
  expect(dialog.queryByRole('button', { name: 'Страх' })).not.toBeInTheDocument()
  await user.dblClick(dialog.getByRole('button', { name: 'Никакого шашлыка!' }))
  expect(socket.commands()).toEqual([{
    event: 'DEFEND_ACTION', data: { roomCode: room.code, requestId: 'attack-1', defenseCardId: 'shield' },
  }])

  act(() => socket.receive(privateTopic, 'PLAYER_PRIVATE_STATE', hand))
  expect(dialog.getByRole('button', { name: /Не защищаться/ })).toBeDisabled()
  act(() => socket.receive(privateTopic, 'DEFENSE_RESOLVED', { roomCode: room.code, requestId: attack.requestId }))
  expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument()

  const exchange = { ...attack, requestId: 'exchange-1', threat: 'EXCHANGE', validCardIds: ['fear'] }
  act(() => socket.receive(privateTopic, 'DEFENSE_REQUIRED', exchange))
  dialog = within(screen.getByRole('alertdialog'))
  expect(dialog.getByText('Предложение обмена')).toBeInTheDocument()
  expect(dialog.getByRole('button', { name: 'Страх' })).toBeEnabled()
  expect(dialog.queryByRole('button', { name: 'Нет уж, спасибо!' })).not.toBeInTheDocument()
  await user.click(dialog.getByRole('button', { name: /Не защищаться/ }))
  expect(socket.commands().at(-1)).toEqual({
    event: 'ACCEPT_ACTION', data: { roomCode: room.code, requestId: 'exchange-1' },
  })
  act(() => socket.receive(privateTopic, 'DEFENSE_RESOLVED', { roomCode: room.code, requestId: exchange.requestId }))

  vi.useFakeTimers({ toFake: ['Date', 'setInterval', 'clearInterval'] })
  act(() => socket.receive(privateTopic, 'DEFENSE_REQUIRED', {
    ...attack, requestId: 'swap-1', threat: 'CHANGE_PLACES',
    deadlineAt: new Date(Date.now() + 2_000).toISOString(), timeoutSeconds: 2,
  }))
  expect(screen.getByText('Попытка поменяться местами')).toBeInTheDocument()
  expect(screen.getByText('Осталось 2 с.')).toBeInTheDocument()
  act(() => vi.advanceTimersByTime(1000))
  expect(screen.getByText('Осталось 1 с.')).toBeInTheDocument()
  act(() => vi.advanceTimersByTime(1000))
  expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument()
  expect(socket.commands()).toHaveLength(2)
})

it('filters reveals by channel and viewer, then removes the cards from the DOM on close', async () => {
  const socket = await joinTestTable()
  const user = userEvent.setup()
  const reveal = {
    roomCode: room.code, playerId: '2', revealId: 'analysis-1', reason: 'ANALYSIS', viewerId: '1',
    cards: [{ code: 'AXE', type: 'ACTION', title: 'Личная карта' }],
  }
  act(() => {
    socket.receive(roomTopic, 'CARDS_REVEALED', reveal)
    socket.receive(privateTopic, 'CARDS_REVEALED', { ...reveal, viewerId: '3' })
  })
  expect(screen.queryByText('Личная карта')).not.toBeInTheDocument()
  act(() => socket.receive(privateTopic, 'CARDS_REVEALED', reveal))
  const privateDialog = screen.getByRole('dialog', { name: /Анализ/ })
  expect(within(privateDialog).getByRole('heading', { name: 'Личная карта' })).toBeInTheDocument()
  await user.click(within(privateDialog).getByRole('button', { name: 'Закрыть' }))
  expect(privateDialog).not.toBeInTheDocument()
  expect(screen.queryByText('Личная карта')).not.toBeInTheDocument()
  act(() => {
    socket.receive(privateTopic, 'CARDS_REVEALED', reveal)
    socket.receive(roomTopic, 'CARDS_REVEALED', {
      ...reveal, revealId: 'toast-1', reason: 'WHISKEY', viewerId: undefined,
      cards: [{ code: 'WHISKEY', type: 'ACTION', title: 'Открытая карта' }],
    })
  })
  const publicDialog = screen.getByRole('dialog', { name: /Виски/ })
  expect(within(publicDialog).getByRole('heading', { name: 'Открытая карта' })).toBeInTheDocument()
  fireEvent(publicDialog, new Event('cancel', { cancelable: true }))
  expect(publicDialog).not.toBeInTheDocument()
  expect(screen.queryByText('Открытая карта')).not.toBeInTheDocument()
})

it('keeps a barred door on its seat edge when occupants swap', async () => {
  const socket = await joinTestTable()
  const edgeLabel = 'Заколоченная дверь между местами 1 и 2'
  const door = screen.getByRole('img', { name: edgeLabel })
  const placement = door.getAttribute('style')
  const seatBefore = screen.getByText('Борис', { exact: true }).closest('li')?.getAttribute('style')
  expect(screen.getByLabelText('Осталось ходов: 2')).toBeInTheDocument()

  act(() => socket.receive(roomTopic, 'GAME_STATE', snapshot(['Борис', 'Анна', 'Вера', 'Глеб'])))
  expect(screen.getByRole('img', { name: edgeLabel })).toHaveAttribute('style', placement)
  expect(screen.getByText('Борис', { exact: true }).closest('li')?.getAttribute('style')).not.toBe(seatBefore)
})

it('uses the server panic routes, reports elimination and shows final roles before leaving', async () => {
  const socket = await joinTestTable()
  const user = userEvent.setup()
  const seats = snapshot().players.map(({ seatIndex, ...player }) => ({ ...player, position: seatIndex }))
  const table = {
    roomCode: room.code, currentTurnPlayerId: '1', turnDirection: 'CLOCKWISE',
    deckCardsCount: 18, discardCardsCount: 0, players: seats, turnPhase: 'DRAW_CARD',
  }
  const hand = {
    roomCode: room.code, telegramId: '1', role: 'THE_THING', availableActions: ['DRAW_CARD', 'DECLARE_NO_HUMANS'],
    cards: [
      { id: 1, name: 'THE_THING', type: 'EVENT', title: 'Нечто' },
      { id: 28, name: 'ANALYSIS', type: 'EVENT', title: 'Анализ' },
      { id: 30, name: 'AXE', type: 'EVENT', title: 'Топор' },
      { id: 32, name: 'SUSPICION', type: 'EVENT', title: 'Подозрение' },
    ],
  }
  act(() => {
    socket.receive(roomTopic, 'GAME_STATE', table)
    socket.receive(privateTopic, 'PLAYER_PRIVATE_STATE', hand)
  })
  expect(screen.queryByRole('button', { name: 'Объявить отсутствие людей' })).not.toBeInTheDocument()
  await user.click(screen.getByRole('button', { name: 'Показать роль и карты' }))
  await user.click(screen.getByRole('button', { name: 'Объявить отсутствие людей' }))
  await user.click(screen.getByRole('button', { name: 'Подтвердить объявление' }))
  expect(socket.sentTo('declare-no-humans')).toEqual([{}])
  act(() => socket.receive('/user/queue/errors', 'ERROR', { message: 'Условия победы пока не выполнены' }))
  expect(screen.getByRole('alert')).toHaveTextContent('Условия победы пока не выполнены')
  await user.click(screen.getByRole('button', { name: 'Взять карту' }))
  expect(socket.sentTo('draw')).toEqual([{}])

  const pendingPanic = {
    ...table, turnPhase: 'AWAITING_PANIC', pendingPanicCard: 'FORGETFULNESS', pendingPanicResponders: ['1'],
  }
  const choice = { requestId: 'forget-1', cardCode: 'FORGETFULNESS', validTargetIds: [], requiredCardsCount: 3, deadlineMillis: Date.now() + 15000 }
  act(() => {
    socket.receive(roomTopic, 'GAME_ACTION', {
      roomCode: room.code, actorId: '1', message: 'Разыгрывается карта паники: Забывчивость',
      cards: [{ name: 'FORGETFULNESS', title: 'Забывчивость', type: 'PANIC' }],
    }, true)
    socket.receive(roomTopic, 'GAME_STATE', pendingPanic)
    socket.receive(privateTopic, 'PLAYER_PRIVATE_STATE', { ...hand, availableActions: ['RESOLVE_PANIC'], panicChoice: choice })
  })
  expect(screen.getByText('Паника · Забывчивость')).toBeInTheDocument()
  const panic = within(screen.getByRole('dialog', { name: 'Забывчивость' }))
  expect(panic.queryByRole('button', { name: 'Нечто' })).not.toBeInTheDocument()
  expect(panic.getByRole('button', { name: 'Подтвердить выбор' })).toBeDisabled()
  for (const title of ['Анализ', 'Топор', 'Подозрение']) await user.click(panic.getByRole('button', { name: title }))
  await user.click(panic.getByRole('button', { name: 'Подтвердить выбор' }))
  expect(socket.sentTo('resolve-panic')).toEqual([{ cardIds: [28, 30, 32], requestId: 'forget-1' }])

  act(() => {
    socket.receive(roomTopic, 'GAME_STATE', { ...pendingPanic, pendingPanicCard: 'CONFESSION_TIME' })
    socket.receive(privateTopic, 'PLAYER_PRIVATE_STATE', {
      ...hand, panicChoice: { ...choice, requestId: 'confess-1', cardCode: 'CONFESSION_TIME', requiredCardsCount: 0 },
    })
  })
  await user.click(within(screen.getByRole('dialog', { name: 'Время признаний' })).getByRole('button', { name: 'Отказаться' }))
  expect(socket.sentTo('resolve-panic').at(-1)).toEqual({ reveal: false, requestId: 'confess-1' })

  const out = { ...seats[1], isAlive: false, eliminationReason: 'FOUR_INFECTIONS' }
  act(() => {
    socket.receive(roomTopic, 'GAME_STATE', { ...table, players: [seats[0], out, ...seats.slice(2)], turnPhase: 'END_TURN_EXCHANGE' })
    socket.receive(privateTopic, 'PLAYER_PRIVATE_STATE', hand)
  })
  expect(screen.getByText('Борис · Выбыл · Четыре карты «Заражение!»')).toBeInTheDocument()
  expect(screen.getByText('Выбыл')).toBeInTheDocument()
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument()

  act(() => socket.receive(roomTopic, 'GAME_OVER', {
    roomCode: room.code, winnerTeam: 'THE_THING_AND_INFECTED', victoryCondition: 'ALL_SURVIVORS_INFECTED',
    winnerPlayerIds: ['1', '3', '4'], revealedPlayers: [
      { ...seats[0], role: 'THE_THING' }, { ...out, role: 'HUMAN' },
      ...seats.slice(2).map((player) => ({ ...player, role: 'INFECTED' })),
    ],
  }, true))
  expect(screen.getByRole('heading', { name: 'Победили Нечто и заражённые' })).toBeInTheDocument()
  expect(screen.getByText('Человек · Выбыл')).toBeInTheDocument()
  expect(screen.getAllByText('Победитель')).toHaveLength(3)
  const leave = vi.fn().mockResolvedValue(new Response(JSON.stringify(room), { status: 200 }))
  vi.stubGlobal('fetch', leave)
  await user.click(screen.getByRole('button', { name: 'Выйти из партии' }))
  expect(leave).toHaveBeenCalledWith(expect.stringContaining('/X7K9M2/leave'), expect.objectContaining({ method: 'POST' }))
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
