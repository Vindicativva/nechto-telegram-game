import type { AvailableAction, GamePlayer, HandCard, PrivateGameState, TableState, TurnDirection } from '../types/game'

const neighborCards = new Set(['FLAMETHROWER', 'ANALYSIS', 'SUSPICION', 'CHANGE_PLACES', 'LOCKED_DOOR'])
const neighborOrSelfCards = new Set(['AXE', 'QUARANTINE'])
const allPlayerCards = new Set(['RUN_AWAY', 'SEDUCTION'])
const untargetedCards = new Set(['WHISKEY', 'PERSEVERANCE', 'LOOK_AROUND'])

function isThing(card: HandCard) {
  return card.code === 'THE_THING' || card.type === 'THE_THING'
}

function isInfection(card: HandCard) {
  return card.code === 'INFECTION' || card.type === 'INFECTION'
}

function isLastInfection(card: HandCard, hand: PrivateGameState) {
  return hand.role === 'INFECTED' && isInfection(card) && hand.cards.filter(isInfection).length === 1
}

function allowsCard(action: AvailableAction, card: HandCard) {
  return action.validCardIds?.includes(card.id) ?? true
}

export function mayDiscard(card: HandCard, hand: PrivateGameState, action?: AvailableAction) {
  return Boolean(action && card.canDiscard !== false && allowsCard(action, card) &&
    !isThing(card) && !isLastInfection(card, hand))
}

export function mayPlay(card: HandCard, action?: AvailableAction) {
  return Boolean(action && card.canPlay !== false && allowsCard(action, card) &&
    !isThing(card) && !isInfection(card) && card.type !== 'DEFENSE')
}

export function mayExchange(card: HandCard, hand: PrivateGameState, action?: AvailableAction) {
  if (card.canExchange === false || isThing(card) || isLastInfection(card, hand)) return false
  if (action ? !allowsCard(action, card) : card.canExchange !== true) return false
  if (!isInfection(card)) return true

  // Only the server can confirm that an infected player may pass this infection to the recipient.
  return hand.role === 'THE_THING' || (hand.role === 'INFECTED' && action?.validCardIds?.includes(card.id) === true)
}

function nextLivingPlayer(table: TableState, fromId: string, direction: TurnDirection) {
  const players = table.players
  let seat = players.findIndex(({ telegramId }) => telegramId === fromId)
  if (seat === -1) return
  const step = direction === 'CLOCKWISE' ? 1 : -1
  let blocked = false

  for (let visited = 1; visited < players.length; visited++) {
    const nextSeat = (seat + step + players.length) % players.length
    const from = players[seat].position
    const next = players[nextSeat]
    blocked ||= table.barredDoors.some(({ seatA, seatB }) =>
      (seatA === from && seatB === next.position) || (seatB === from && seatA === next.position),
    )
    if (next.isAlive) return { player: next, blocked }
    seat = nextSeat
  }
}

export function exchangeTarget(table: TableState, from: GamePlayer) {
  const next = nextLivingPlayer(table, from.telegramId, table.direction)
  if (!from.isAlive || from.quarantined || !next || next.blocked || next.player.quarantined) return
  return next.player
}

export function playTargets(table: TableState, self: GamePlayer, card: HandCard, action: AvailableAction) {
  const neighborsOnly = neighborCards.has(card.code) || neighborOrSelfCards.has(card.code)
  const allowedIds = action.validTargetPlayerIds
  const required = neighborsOnly || allPlayerCards.has(card.code) ||
    (!untargetedCards.has(card.code) && Boolean(allowedIds?.length))
  if (!required) return { required, players: [] }

  const neighbors = [
    nextLivingPlayer(table, self.telegramId, 'CLOCKWISE'),
    nextLivingPlayer(table, self.telegramId, 'COUNTER_CLOCKWISE'),
  ].filter((neighbor) => neighbor !== undefined)

  const players = table.players.filter((player) => {
    if (!player.isAlive || player.quarantined || (allowedIds && !allowedIds.includes(player.telegramId))) return false
    if (player.telegramId === self.telegramId) return neighborOrSelfCards.has(card.code)

    const routes = neighbors.filter(({ player: next }) => next.telegramId === player.telegramId)
    return routes.length ? routes.some(({ blocked }) => !blocked) : !neighborsOnly
  })
  return { required, players }
}
