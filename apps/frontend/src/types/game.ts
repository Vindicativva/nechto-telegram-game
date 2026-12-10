export type PlayerRole = 'HUMAN' | 'INFECTED' | 'THE_THING'
export type TurnDirection = 'CLOCKWISE' | 'COUNTER_CLOCKWISE'
export type TurnPhase = 'DRAW_CARD' | 'PLAY_OR_DISCARD' | 'EXCHANGE' | 'WAITING_FOR_EXCHANGE_REPLY' | 'AWAITING_PANIC' | 'GAME_OVER'

export type EliminationReason = 'FLAMETHROWER' | 'FOUR_INFECTIONS' | 'DISCONNECT_TIMEOUT'

export interface GamePlayer {
  telegramId: string
  name: string
  position: number
  isAlive: boolean
  quarantined: boolean
  quarantineTurns?: number
  disconnected: boolean
  disconnectedAt?: string
  eliminationReason?: EliminationReason
}

export interface TableState {
  players: GamePlayer[]
  activePlayerId: string
  direction: TurnDirection
  phase?: TurnPhase
  turnNumber?: number
  barredDoors: { seatA: number; seatB: number }[]
  deckCount: number
  discardCount: number
  nativeRoutes?: boolean
  panicCard?: string
  panicResponders: string[]
  exchangeRecipientId?: string
}

export interface HandCard {
  id: string
  code: string
  title: string
  type: string
  description?: string
  canPlay?: boolean
  canDiscard?: boolean
  canExchange?: boolean
}

export type TurnAction = 'DRAW_CARD' | 'PLAY_CARD' | 'DISCARD_CARD' | 'OFFER_EXCHANGE' | 'ACCEPT_EXCHANGE'

export interface AvailableAction {
  type: TurnAction
  validCardIds?: string[]
  validTargetPlayerIds?: string[]
}

export interface PrivateGameState {
  role: PlayerRole
  cards: HandCard[]
  actions: AvailableAction[]
  panicChoice?: PanicChoice
  canDeclareVictory: boolean
}

export interface PanicChoice {
  requestId: string
  cardCode: string
  validTargetIds: string[]
  requiredCardsCount: number
  deadlineMillis: number
}

export interface GameResult {
  winnerTeam: 'HUMANS' | 'THE_THING_AND_INFECTED' | 'THE_THING'
  winnerPlayerIds: string[]
  victoryCondition: 'THE_THING_ELIMINATED' | 'ALL_SURVIVORS_INFECTED' | 'THE_THING_LAST_SURVIVOR'
  players: { telegramId: string; name: string; role: PlayerRole; isAlive: boolean; eliminationReason?: EliminationReason }[]
}

export interface ExchangeRequest {
  fromPlayerId: string
  turnNumber?: number
}

export type DefenseThreat = 'FLAMETHROWER' | 'EXCHANGE' | 'CHANGE_PLACES' | 'RUN_AWAY'

export interface DefenseRequest {
  requestId: string
  fromPlayerId: string
  threat: DefenseThreat
  deadline: number
  duration: number
  validCardIds?: string[]
}

export type CardFace = Pick<HandCard, 'code' | 'title' | 'type' | 'description'>

export interface CardReveal {
  revealId: string
  playerId: string
  reason: 'ANALYSIS' | 'SUSPICION' | 'FEAR' | 'WHISKEY' | 'OOPS' | 'CONFESSION_TIME' | 'JUST_BETWEEN_US'
  cards: CardFace[]
}

export type TurnCommand =
  | { event: 'DRAW_CARD'; data: { roomCode: string } }
  | { event: 'PLAY_CARD'; data: { roomCode: string; cardId: string; targetPlayerId?: string } }
  | { event: 'DISCARD_CARD' | 'ACCEPT_EXCHANGE'; data: { roomCode: string; cardId: string } }
  | { event: 'OFFER_EXCHANGE'; data: { roomCode: string; cardId: string; targetPlayerId: string } }
  | { event: 'DEFEND_ACTION' | 'DEFEND_EXCHANGE'; data: { roomCode: string; requestId: string; defenseCardId: string } }
  | { event: 'ACCEPT_ACTION'; data: { roomCode: string; requestId: string } }
  | { event: 'DECLARE_NO_HUMANS'; data: { roomCode: string } }
  | { event: 'RESOLVE_PANIC'; data: { roomCode: string; panicId: string; targetPlayerId?: string; cardId?: string; cardIds?: string[]; reveal?: boolean } }
