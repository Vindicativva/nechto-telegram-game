export type PlayerRole = 'HUMAN' | 'INFECTED' | 'THE_THING'
export type TurnDirection = 'CLOCKWISE' | 'COUNTER_CLOCKWISE'
export type TurnPhase = 'DRAW_CARD' | 'PLAY_OR_DISCARD' | 'EXCHANGE' | 'WAITING_FOR_EXCHANGE_REPLY'

export interface GamePlayer {
  telegramId: string
  name: string
  position: number
  isAlive: boolean
  quarantined: boolean
  disconnected: boolean
}

export interface TableState {
  players: GamePlayer[]
  activePlayerId: string
  direction: TurnDirection
  phase?: TurnPhase
  deckCount: number
  discardCount: number
}

export interface HandCard {
  id: string
  code: string
  title: string
  type: string
  description?: string
}

export interface PrivateGameState {
  role: PlayerRole
  cards: HandCard[]
}
