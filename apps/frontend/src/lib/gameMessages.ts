import type {
  AvailableAction, CardFace, CardReveal, DefenseRequest, ExchangeRequest, GamePlayer, HandCard,
  PrivateGameState, TableState, TurnAction, TurnPhase,
} from '../types/game'
import { MAX_PLAYERS, MIN_PLAYERS } from '../types/room'

type MessageData = Record<string, unknown>

function asRecord(value: unknown): MessageData | undefined {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
    ? value as MessageData
    : undefined
}

export function parseSocketMessage(body: string) {
  try {
    const frame = asRecord(JSON.parse(body))
    const event = frame?.event ?? frame?.type
    if (typeof event === 'string') return { event, data: asRecord(frame?.data) }
  } catch {
    // Ignore malformed frames without interrupting the subscription.
  }
}

function count(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
}

function readPlayer(value: unknown): GamePlayer | undefined {
  const player = asRecord(value)
  const position = player?.position ?? player?.seatIndex
  if (!player || typeof player.telegramId !== 'string' || !count(position) ||
      typeof player.isAlive !== 'boolean') return

  return {
    telegramId: player.telegramId,
    name: String(player.displayName || player.username || player.telegramId),
    position,
    isAlive: player.isAlive,
    quarantined: player.quarantined === true || (count(player.quarantineRounds) && player.quarantineRounds > 0),
    quarantineTurns: count(player.quarantineRounds) && player.quarantineRounds > 0 ? player.quarantineRounds : undefined,
    disconnected: player.connectionStatus === 'DISCONNECTED',
  }
}

const phases: readonly string[] = ['DRAW_CARD', 'PLAY_OR_DISCARD', 'EXCHANGE', 'WAITING_FOR_EXCHANGE_REPLY']

export function readTable(data: MessageData | undefined, roomCode: string): TableState | undefined {
  if (data?.roomCode !== roomCode || !Array.isArray(data.players) ||
      data.players.length < MIN_PLAYERS || data.players.length > MAX_PLAYERS) return

  // The deployed start event uses flat fields. The gameplay protocol groups them by purpose.
  const turn = asRecord(data.turnInfo)
  const table = asRecord(data.tableInfo)
  const obstacles = asRecord(table?.activeObstacles)
  const activePlayerId = turn?.activePlayerId ?? data.currentTurnPlayerId
  const direction = turn?.direction ?? data.turnDirection
  const deckCount = table?.deckCardsCount ?? data.deckCardsCount
  const discardCount = table?.discardPileCardsCount ?? data.discardCardsCount
  const phase = turn?.currentPhase ?? (turn ? undefined : 'DRAW_CARD')
  if (typeof activePlayerId !== 'string' || !count(deckCount) || !count(discardCount) ||
      (direction !== 'CLOCKWISE' && direction !== 'COUNTER_CLOCKWISE')) return

  const players = data.players.map(readPlayer)
  if (!players.every((player) => player !== undefined) ||
      new Set(players.map((player) => player.position)).size !== players.length ||
      new Set(players.map((player) => player.telegramId)).size !== players.length ||
      !players.some((player) => player.telegramId === activePlayerId)) return

  const quarantinedSeats = new Map<number, number | undefined>()
  if (Array.isArray(obstacles?.quarantinedSeats)) {
    for (const value of obstacles.quarantinedSeats) {
      const entry = asRecord(value)
      if (count(value)) quarantinedSeats.set(value, undefined)
      if (count(entry?.seatIndex) && count(entry.remainingTurns) && entry.remainingTurns > 0) {
        quarantinedSeats.set(entry.seatIndex, entry.remainingTurns)
      }
    }
  }
  const sortedPlayers = players.sort((a, b) => a.position - b.position)
  const doors: TableState['barredDoors'] = []
  if (Array.isArray(obstacles?.barredDoors)) {
    for (const value of obstacles.barredDoors) {
      const door = asRecord(value)
      if (!count(door?.seatA) || !count(door.seatB)) continue
      const seatA = Math.min(door.seatA, door.seatB)
      const seatB = Math.max(door.seatA, door.seatB)
      const indexA = sortedPlayers.findIndex(({ position }) => position === seatA)
      const indexB = sortedPlayers.findIndex(({ position }) => position === seatB)
      const adjacent = indexA >= 0 && (indexB - indexA === 1 ||
        (indexA === 0 && indexB === sortedPlayers.length - 1))
      if (adjacent && !doors.some((door) => door.seatA === seatA && door.seatB === seatB)) doors.push({ seatA, seatB })
    }
  }

  return {
    players: sortedPlayers.map((player) => ({
      ...player,
      quarantined: player.quarantined || quarantinedSeats.has(player.position),
      quarantineTurns: quarantinedSeats.get(player.position) ?? player.quarantineTurns,
    })),
    activePlayerId,
    direction,
    deckCount,
    discardCount,
    phase: typeof phase === 'string' && phases.includes(phase) ? phase as TurnPhase : undefined,
    turnNumber: count(turn?.turnNumber) ? turn.turnNumber : undefined,
    barredDoors: doors,
  }
}

function readCardFace(value: unknown): CardFace | undefined {
  const card = asRecord(value)
  const code = card?.code ?? card?.cardCode ?? card?.name
  const title = card?.title ?? card?.russianName
  if (!card || typeof code !== 'string' ||
      typeof title !== 'string' || typeof card.type !== 'string') return

  return {
    code,
    title,
    type: card.type,
    description: typeof card.description === 'string' ? card.description : undefined,
  }
}

function readCard(value: unknown): HandCard | undefined {
  const card = asRecord(value)
  const id = card?.cardId ?? card?.id
  const face = readCardFace(card)
  if (!card || !face || (typeof id !== 'string' && !count(id))) return

  return {
    ...face,
    id: String(id),
    canPlay: typeof card.canPlay === 'boolean' ? card.canPlay : undefined,
    canDiscard: typeof card.canDiscard === 'boolean' ? card.canDiscard : undefined,
    canExchange: typeof card.canExchange === 'boolean' ? card.canExchange : undefined,
  }
}

export function readDefenseRequest(
  data: MessageData | undefined, roomCode: string, telegramId: string, now = Date.now(),
): DefenseRequest | undefined {
  if (data?.roomCode !== roomCode || data.targetPlayerId !== telegramId ||
      typeof data.requestId !== 'string' || !data.requestId || typeof data.fromPlayerId !== 'string' ||
      data.fromPlayerId === telegramId || typeof data.deadlineAt !== 'string') return

  const { threat } = data
  if (threat !== 'FLAMETHROWER' && threat !== 'EXCHANGE' && threat !== 'CHANGE_PLACES' && threat !== 'RUN_AWAY') return
  const deadline = Date.parse(data.deadlineAt)
  if (!Number.isFinite(deadline) || deadline <= now) return
  const seconds = data.timeoutSeconds

  return {
    requestId: data.requestId,
    fromPlayerId: data.fromPlayerId,
    threat,
    deadline,
    duration: count(seconds) && seconds > 0 ? seconds * 1000 : deadline - now,
    validCardIds: Array.isArray(data.validCardIds) ? data.validCardIds.filter((id) => typeof id === 'string') : undefined,
  }
}

export function readCardReveal(
  data: MessageData | undefined, roomCode: string, viewerId?: string,
): CardReveal | undefined {
  if (data?.roomCode !== roomCode || typeof data.revealId !== 'string' || !data.revealId ||
      typeof data.playerId !== 'string' || !Array.isArray(data.cards)) return

  const { reason } = data
  if (viewerId === undefined ? reason !== 'WHISKEY' || data.viewerId !== undefined :
    data.viewerId !== viewerId || (reason !== 'ANALYSIS' && reason !== 'SUSPICION' && reason !== 'FEAR')) return

  const single = reason === 'SUSPICION' || reason === 'FEAR'
  if (data.cards.length === 0 || (single && data.cards.length !== 1)) return
  const cards = data.cards.map(readCardFace)
  if (!cards.every((card) => card !== undefined)) return
  return { revealId: data.revealId, playerId: data.playerId, reason: reason as CardReveal['reason'], cards }
}

const actionTypes: readonly string[] = ['DRAW_CARD', 'PLAY_CARD', 'DISCARD_CARD', 'OFFER_EXCHANGE', 'ACCEPT_EXCHANGE']

function readActions(value: unknown): AvailableAction[] {
  if (!Array.isArray(value)) return []
  // Legacy start snapshots list strings even when there is no command handler.
  return value.flatMap((item) => {
    const action = asRecord(item)
    if (typeof action?.type !== 'string' || !actionTypes.includes(action.type)) return []
    return [{
      type: action.type as TurnAction,
      validCardIds: Array.isArray(action.validCardIds) ? action.validCardIds.map(String) : undefined,
      validTargetPlayerIds: Array.isArray(action.validTargetPlayerIds) ? action.validTargetPlayerIds.map(String) : undefined,
    }]
  })
}

export function readPrivateState(
  data: MessageData | undefined,
  roomCode: string,
  telegramId: string,
): PrivateGameState | undefined {
  if (data?.telegramId !== telegramId || (data.roomCode !== undefined && data.roomCode !== roomCode)) return
  const { role } = data
  const hand = data.hand ?? data.cards
  if ((role !== 'HUMAN' && role !== 'INFECTED' && role !== 'THE_THING') || !Array.isArray(hand)) return

  const cards = hand.map(readCard)
  if (!cards.every((card) => card !== undefined)) return
  return { role, cards, actions: readActions(data.availableActions) }
}

export function readExchangeRequest(
  data: MessageData | undefined,
  roomCode: string,
  telegramId: string,
): ExchangeRequest | undefined {
  if (typeof data?.fromPlayerId !== 'string' || data.fromPlayerId === telegramId ||
      (data.roomCode !== undefined && data.roomCode !== roomCode) ||
      (data.targetPlayerId !== undefined && data.targetPlayerId !== telegramId)) return
  return {
    fromPlayerId: data.fromPlayerId,
    turnNumber: count(data.turnNumber) ? data.turnNumber : undefined,
  }
}
