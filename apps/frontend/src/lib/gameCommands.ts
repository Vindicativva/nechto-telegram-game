import type { TurnCommand } from '../types/game'

const routes: Record<TurnCommand['event'], string> = {
  DRAW_CARD: 'draw',
  PLAY_CARD: 'play',
  DISCARD_CARD: 'discard',
  OFFER_EXCHANGE: 'exchange',
  ACCEPT_EXCHANGE: 'accept-exchange',
  DEFEND_ACTION: 'defend',
  DEFEND_EXCHANGE: 'defend',
  ACCEPT_ACTION: 'accept-action',
  DECLARE_NO_HUMANS: 'declare-no-humans',
  RESOLVE_PANIC: 'resolve-panic',
}

export function encodeGameCommand(command: TurnCommand, nativeRoutes?: boolean) {
  const base = `/app/room/${encodeURIComponent(command.data.roomCode)}`
  if (!nativeRoutes && command.event !== 'RESOLVE_PANIC' && command.event !== 'DECLARE_NO_HUMANS') {
    return { destination: `${base}/game`, body: JSON.stringify(command) }
  }

  const data = command.data
  const cardId = 'cardId' in data ? data.cardId : 'defenseCardId' in data ? data.defenseCardId : undefined
  return {
    destination: `${base}/${routes[command.event]}`,
    body: JSON.stringify({
      cardId: cardId === undefined ? undefined : Number(cardId),
      cardIds: 'cardIds' in data ? data.cardIds?.map(Number) : undefined,
      targetTelegramId: 'targetPlayerId' in data ? data.targetPlayerId : undefined,
      reveal: 'reveal' in data ? data.reveal : undefined,
      requestId: 'panicId' in data ? data.panicId : undefined,
    }),
  }
}
