import { useEffect, useId, useRef, useState } from 'react'
import { describeCard } from '../lib/cardReference'
import type { CardReveal, DefenseRequest, DefenseThreat, HandCard } from '../types/game'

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
      {error && <p className="game-action-error" role="alert">{error}</p>}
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
      <p>Карты игрока «{playerName}» · {reveal.reason === 'WHISKEY' ? 'видны всем' : 'видны только вам'}</p>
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
