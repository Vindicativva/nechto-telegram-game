import { getErrorMessage, readApiError } from '../api/errors'
import type {
  AvailableAction, CardFace, CardReveal, DefenseRequest, EliminationReason, ExchangeRequest, GamePlayer, GameResult,
  HandCard, PanicChoice, PlayerRole, PrivateGameState, TableState, TurnAction, TurnPhase,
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
    if (typeof event === 'string') return { event, data: asRecord(frame?.data) ?? frame }
  } catch {
    // Ignore malformed frames without interrupting the subscription.
  }
}

function count(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
}

function strings(value: unknown): string[] {
  return Array.isArray(value) ? value.filter((item) => typeof item === 'string') : []
}

function readRole(value: unknown): value is PlayerRole {
  return value === 'THE_THING' || value === 'HUMAN' || value === 'INFECTED'
}

function readElimination(value: unknown): EliminationReason | undefined {
  if (value === 'FLAMETHROWER' || value === 'FOUR_INFECTIONS' || value === 'DISCONNECT_TIMEOUT') return value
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
    disconnectedAt: typeof player.disconnectedAt === 'string' ? player.disconnectedAt : undefined,
    eliminationReason: readElimination(player.eliminationReason),
  }
}

const phases: readonly string[] = [
  'DRAW_CARD', 'PLAY_OR_DISCARD', 'EXCHANGE', 'WAITING_FOR_EXCHANGE_REPLY', 'AWAITING_PANIC', 'GAME_OVER',
]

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
  const exchangeRecipientId = typeof data.awaitingDefensePlayerId === 'string' &&
    ['EXCHANGE', 'SEDUCTION', 'LETS_BE_FRIENDS'].includes(String(data.pendingAction)) ? data.awaitingDefensePlayerId : undefined
  const phase = turn?.currentPhase ?? (
    data.turnPhase === 'END_TURN_EXCHANGE' ? 'EXCHANGE' :
    data.turnPhase === 'AWAITING_DEFENSE' && exchangeRecipientId ? 'WAITING_FOR_EXCHANGE_REPLY' :
    data.turnPhase ?? (turn ? undefined : 'DRAW_CARD')
  )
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
  if (Array.isArray(data.lockedDoorEdges)) {
    for (const edge of data.lockedDoorEdges) {
      if (count(edge) && edge < sortedPlayers.length) {
        doors.push({ seatA: sortedPlayers[edge].position, seatB: sortedPlayers[(edge + 1) % sortedPlayers.length].position })
      }
    }
  }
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
    nativeRoutes: typeof data.turnPhase === 'string',
    panicCard: typeof data.pendingPanicCard === 'string' ? data.pendingPanicCard : undefined,
    panicResponders: strings(data.pendingPanicResponders),
    exchangeRecipientId,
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
  return value.flatMap((item) => {
    if (item === 'PLAY_OR_DISCARD') return [{ type: 'PLAY_CARD' }, { type: 'DISCARD_CARD' }]
    if (item === 'END_TURN_EXCHANGE') return [{ type: 'OFFER_EXCHANGE' }]
    if (typeof item === 'string' && actionTypes.includes(item)) return [{ type: item as TurnAction }]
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
  if (!readRole(role) || !Array.isArray(hand)) return

  const cards = hand.map(readCard)
  if (!cards.every((card) => card !== undefined)) return
  const choice = asRecord(data.panicChoice)
  const panicChoice: PanicChoice | undefined = choice && typeof choice.requestId === 'string' &&
    typeof choice.cardCode === 'string' && count(choice.requiredCardsCount) && count(choice.deadlineMillis) ? {
      requestId: choice.requestId, cardCode: choice.cardCode, requiredCardsCount: choice.requiredCardsCount,
      deadlineMillis: choice.deadlineMillis, validTargetIds: strings(choice.validTargetIds),
    } : undefined
  return {
    role, cards, actions: readActions(data.availableActions), panicChoice,
    canDeclareVictory: role === 'THE_THING' && strings(data.availableActions).includes('DECLARE_NO_HUMANS'),
  }
}

export function readGameResult(data: MessageData | undefined, roomCode: string): GameResult | undefined {
  if (data?.roomCode !== roomCode || !Array.isArray(data.revealedPlayers) ||
      data.revealedPlayers.length === 0 || !Array.isArray(data.winnerPlayerIds)) return
  const { winnerTeam, victoryCondition } = data
  if (winnerTeam !== 'HUMANS' && winnerTeam !== 'THE_THING' && winnerTeam !== 'THE_THING_AND_INFECTED') return
  if (victoryCondition !== 'THE_THING_ELIMINATED' && victoryCondition !== 'ALL_SURVIVORS_INFECTED' &&
      victoryCondition !== 'THE_THING_LAST_SURVIVOR') return
  const players: GameResult['players'] = []
  for (const value of data.revealedPlayers) {
    const player = asRecord(value)
    if (typeof player?.telegramId !== 'string' || !readRole(player.role) || typeof player.isAlive !== 'boolean') return
    players.push({
      telegramId: player.telegramId, name: String(player.displayName || player.telegramId),
      role: player.role, isAlive: player.isAlive, eliminationReason: readElimination(player.eliminationReason),
    })
  }
  return { winnerTeam, victoryCondition, players, winnerPlayerIds: strings(data.winnerPlayerIds) }
}

export function readPanicPlayed(data: MessageData | undefined, roomCode: string): CardFace | undefined {
  if (data?.roomCode !== roomCode || !Array.isArray(data.cards) || data.cards.length !== 1 ||
      typeof data.message !== 'string' || !data.message.startsWith('Разыгрывается карта паники:')) return
  const card = readCardFace(data.cards[0])
  if (card?.type === 'PANIC') return card
}

export function readPanicReveal(data: MessageData | undefined, roomCode: string, viewerId?: string): CardReveal | undefined {
  if (data?.roomCode !== roomCode || typeof data.actorId !== 'string' ||
      typeof data.message !== 'string' || !Array.isArray(data.cards) || data.cards.length === 0) return
  let reason: CardReveal['reason']
  if (viewerId === undefined && data.message.startsWith('«Время признаний»: карты игрока раскрыты')) {
    reason = 'CONFESSION_TIME'
  } else if (viewerId === undefined && data.message.startsWith('«Чупс!»: карты игрока раскрыты всем')) {
    reason = 'OOPS'
  } else if (viewerId !== undefined && data.targetId === viewerId && data.message.startsWith('«Только между нами…»: карты игрока')) {
    reason = 'JUST_BETWEEN_US'
  } else return
  const cards = data.cards.map(readCardFace)
  if (!cards.every((card) => card !== undefined)) return
  return { playerId: data.actorId, reason, cards, revealId: `${reason}/${data.actorId}/${String(data.timestamp)}` }
}

export function readCommandError(body: string): string | undefined {
  try {
    return getErrorMessage(readApiError(400, JSON.parse(body)))
  } catch {
    // Ignore invalid error frames.
  }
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
