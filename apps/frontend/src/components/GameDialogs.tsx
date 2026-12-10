import { useEffect, useId, useRef, useState } from 'react'
import { ErrorBanner } from './ErrorBanner'
import { describeCard } from '../lib/cardReference'
import { panicTitles } from '../lib/gameLabels'
import { mayDiscard, mayExchange } from '../lib/turnRules'
import type { CardReveal, DefenseRequest, DefenseThreat, GamePlayer, HandCard, PanicChoice, PrivateGameState, TurnCommand } from '../types/game'

const threats: Record<DefenseThreat, string> = {
  FLAMETHROWER: 'Атака «Огнемётом»',
  EXCHANGE: 'Предложение обмена',
  CHANGE_PLACES: 'Попытка поменяться местами',
  RUN_AWAY: 'Попытка поменяться местами',
}

const defenses: Record<DefenseThreat, readonly string[]> = {
  FLAMETHROWER: ['NO_BARBECUE'],
  EXCHANGE: ['FEAR', 'NO_THANKS', 'MISSED'],
  CHANGE_PLACES: ['IM_FINE_HERE'],
  RUN_AWAY: ['IM_FINE_HERE'],
}

function useModal() {
  const ref = useRef<HTMLDialogElement>(null)
  useEffect(() => {
    const dialog = ref.current
    if (!dialog) return
    dialog.showModal()
    return () => {
      if (dialog.open) dialog.close()
    }
  }, [])
  return ref
}

interface DefenseDialogProps {
  request: DefenseRequest
  fromName: string
  hand: HandCard[]
  pending: boolean
  connected: boolean
  error?: string
  onRespond: (cardId?: string) => void
  onExpire: (requestId: string) => void
}

export function DefenseDialog({
  request, fromName, hand, pending, connected, error, onRespond, onExpire,
}: DefenseDialogProps) {
  const dialog = useModal()
  const headingId = useId()
  const threatId = useId()
  const [remaining, setRemaining] = useState(() => Math.max(0, request.deadline - Date.now()))
  const { requestId, deadline, duration, threat, validCardIds } = request
  const cards = hand.filter(({ code, id }) => defenses[threat].includes(code) &&
    (validCardIds === undefined || validCardIds.includes(id)))
  const blocked = !connected || pending || remaining === 0

  useEffect(() => {
    const interval = window.setInterval(() => {
      const next = Math.max(0, deadline - Date.now())
      setRemaining(next)
      if (next === 0) {
        window.clearInterval(interval)
        onExpire(requestId)
      }
    }, 250)
    return () => window.clearInterval(interval)
  }, [deadline, onExpire, requestId])

  function respond(cardId?: string) {
    if (!blocked) onRespond(cardId)
  }

  return (
    <dialog className="game-rules game-event-dialog" ref={dialog} role="alertdialog"
      aria-labelledby={headingId} aria-describedby={threatId} onCancel={(event) => event.preventDefault()}>
      <h2 id={headingId}>Реакция защиты</h2>
      <p id={threatId}><strong>{threats[threat]}</strong> · {fromName}</p>
      <div className="game-defense-timer">
        <span>Осталось {Math.ceil(remaining / 1000)} с.</span>
        <progress aria-label="Время на защиту" max={duration} value={Math.min(remaining, duration)} />
      </div>
      {error && <ErrorBanner inline message={error} />}
      {pending && <p role="status">Ожидаем ответ сервера…</p>}
      {cards.length === 0 && <p>Подходящих карт защиты нет.</p>}
      <div className="game-modal-buttons">
        {cards.map((card) => (
          <button key={card.id} className="btn btn-primary" type="button" disabled={blocked}
            onClick={() => respond(card.id)}>
            {card.title}
          </button>
        ))}
        <button className="btn btn-secondary" type="button" disabled={blocked} onClick={() => respond()}>
          Принять действие / Не защищаться
        </button>
      </div>
    </dialog>
  )
}

const revealTitles: Record<CardReveal['reason'], string> = {
  ANALYSIS: 'Анализ · рука игрока',
  SUSPICION: 'Подозрение · случайная карта',
  FEAR: 'Страх · отклонённая карта',
  WHISKEY: 'Виски · открытая рука',
  CONFESSION_TIME: 'Время признаний · открытая рука',
  OOPS: 'Чупс! · открытая рука',
  JUST_BETWEEN_US: 'Только между нами… · рука соседа',
}

export function CardRevealDialog({ reveal, playerName, onDismiss }: {
  reveal: CardReveal
  playerName: string
  onDismiss: (revealId: string) => void
}) {
  const dialog = useModal()
  const headingId = useId()
  function dismiss() {
    onDismiss(reveal.revealId)
  }

  return (
    <dialog className="game-rules game-event-dialog" ref={dialog} aria-labelledby={headingId}
      onCancel={(event) => {
        event.preventDefault()
        dismiss()
      }}>
      <div className="game-section-heading">
        <h2 id={headingId}>{revealTitles[reveal.reason]}</h2>
        <button className="btn btn-ghost btn-small" type="button" onClick={dismiss}>Закрыть</button>
      </div>
      <p>Карты игрока «{playerName}» · {['WHISKEY', 'CONFESSION_TIME', 'OOPS'].includes(reveal.reason) ? 'видны всем' : 'видны только вам'}</p>
      <ul className="game-hand-list">
        {reveal.cards.map((card, index) => {
          const { type, effect } = describeCard(card)
          return (
            <li className="game-card" key={`${index}-${card.code}`}>
              <span className="game-card-type">{type}</span>
              <h3>{card.title}</h3>
              <p>{effect}</p>
            </li>
          )
        })}
      </ul>
    </dialog>
  )
}

type PanicSelection = Omit<Extract<TurnCommand, { event: 'RESOLVE_PANIC' }>['data'], 'roomCode' | 'panicId'>

export function PanicDialog({ choice, hand, players, blocked, error, onSubmit }: {
  choice: PanicChoice
  hand: PrivateGameState
  players: GamePlayer[]
  blocked: boolean
  error?: string
  onSubmit: (selection: PanicSelection) => void
}) {
  const modal = useModal()
  const titleId = useId()
  const [targetId, setTargetId] = useState<string>()
  const [selectedIds, setSelectedIds] = useState<string[]>([])
  const [expired, setExpired] = useState(() => Date.now() >= choice.deadlineMillis)
  const { cardCode, requiredCardsCount, deadlineMillis } = choice
  const needsConfession = cardCode === 'CONFESSION_TIME'
  const exchangesCard = cardCode === 'LETS_BE_FRIENDS' || cardCode === 'CHAIN_REACTION'
  const needsTarget = ['ONE_TWO', 'GET_OUT', 'LETS_BE_FRIENDS', 'JUST_BETWEEN_US'].includes(cardCode)
  const targets = players.filter(({ telegramId, isAlive }) => isAlive && choice.validTargetIds.includes(telegramId))
  const selectedTarget = needsTarget ? targets.find(({ telegramId }) => telegramId === targetId) : undefined
  const available = hand.cards.filter((card) => exchangesCard
    ? mayExchange(card, hand, { type: 'OFFER_EXCHANGE' })
    : mayDiscard(card, hand, { type: 'DISCARD_CARD' }))
  const selectedCards = available.filter(({ id }) => selectedIds.includes(id))
  const disabled = blocked || expired

  useEffect(() => {
    const timeout = window.setTimeout(() => setExpired(true), Math.max(0, deadlineMillis - Date.now()))
    return () => window.clearTimeout(timeout)
  }, [deadlineMillis])

  function chooseCard(card: HandCard) {
    if (selectedIds.includes(card.id)) {
      setSelectedIds(selectedIds.filter((id) => id !== card.id))
    } else if (requiredCardsCount === 1) {
      setSelectedIds([card.id])
    } else if (selectedIds.length < requiredCardsCount) {
      const lastInfection = hand.role === 'INFECTED' && card.code === 'INFECTION' &&
        hand.cards.filter(({ code, id }) => code === 'INFECTION' && !selectedIds.includes(id)).length <= 1
      if (!lastInfection) setSelectedIds([...selectedIds, card.id])
    }
  }

  function choose() {
    if (disabled || (needsTarget && !selectedTarget) || selectedCards.length !== requiredCardsCount) return
    onSubmit({
      targetPlayerId: selectedTarget?.telegramId,
      cardIds: cardCode === 'FORGETFULNESS' ? selectedCards.map(({ id }) => id) : undefined,
      cardId: cardCode !== 'FORGETFULNESS' ? selectedCards[0]?.id : undefined,
    })
  }

  return (
    <dialog ref={modal} className="game-rules game-event-dialog" aria-labelledby={titleId}
      onCancel={(event) => event.preventDefault()}>
      <h2 id={titleId}>{panicTitles[cardCode] ?? cardCode}</h2>
      {error && <ErrorBanner inline message={error} />}
      {expired && <p role="status">Время выбора вышло. Ожидаем решение сервера.</p>}
      {needsConfession ? (
        <>
          <p>Показать свою руку всем участникам?</p>
          <div className="game-modal-buttons">
            <button type="button" className="btn btn-primary" disabled={disabled} onClick={() => onSubmit({ reveal: true })}>Раскрыть карты</button>
            <button type="button" className="btn btn-secondary" disabled={disabled} onClick={() => onSubmit({ reveal: false })}>Отказаться</button>
          </div>
        </>
      ) : (
        <>
          {needsTarget && (
            <fieldset disabled={disabled} className="game-panic-choice">
              <legend>Выберите игрока</legend>
              {targets.map(({ telegramId, name }) => (
                <button key={telegramId} type="button" className="btn btn-secondary"
                  aria-pressed={targetId === telegramId} onClick={() => setTargetId(telegramId)}>{name}</button>
              ))}
            </fieldset>
          )}
          {requiredCardsCount > 0 && (
            <fieldset disabled={disabled} className="game-panic-choice">
              <legend>{exchangesCard ? 'Карты для передачи' : 'Карты для замены'} · {selectedCards.length} / {requiredCardsCount}</legend>
              {available.map((card) => (
                <button key={card.id} type="button" className="btn btn-secondary" aria-pressed={selectedIds.includes(card.id)}
                  onClick={() => chooseCard(card)}>{card.title}</button>
              ))}
            </fieldset>
          )}
          <button className="btn btn-primary" type="button" onClick={choose}
            disabled={disabled || (needsTarget && !selectedTarget) || selectedCards.length !== requiredCardsCount}>
            Подтвердить выбор
          </button>
        </>
      )}
    </dialog>
  )
}
