import { useEffect, useRef, useState } from 'react'
import { CardRevealDialog, DefenseDialog, PanicDialog } from '../components/GameDialogs'
import { ErrorBanner } from '../components/ErrorBanner'
import { ReconnectBanner } from '../components/ReconnectBanner'
import { GameRules } from '../components/GameRules'
import { describeCard } from '../lib/cardReference'
import { eliminationLabels, panicTitles, roleLabels } from '../lib/gameLabels'
import { hapticSelection } from '../lib/telegram'
import { exchangeTarget, mayDiscard, mayExchange, mayPlay, playTargets } from '../lib/turnRules'
import type {
  CardFace, CardReveal, DefenseRequest, ExchangeRequest, GamePlayer, PlayerRole, PrivateGameState, TableState, TurnCommand, TurnPhase,
} from '../types/game'
import './GameScreen.css'

const phaseLabels: Record<TurnPhase, string> = {
  DRAW_CARD: 'Добор карты',
  PLAY_OR_DISCARD: 'Розыгрыш или сброс',
  EXCHANGE: 'Обмен картами',
  WAITING_FOR_EXCHANGE_REPLY: 'Ожидание ответа на обмен',
  AWAITING_PANIC: 'Разыгрывается паника',
  GAME_OVER: 'Партия завершена',
}

// Clockwise seats around the table, with space for labels at phone widths.
const seats = [
  [50, 8], [84, 8], [84, 29], [84, 50], [84, 71], [84, 92],
  [50, 92], [16, 92], [16, 71], [16, 50], [16, 29], [16, 8],
]

interface GameTableProps {
  table: TableState
  playerId: string
  targets: GamePlayer[]
  targetId?: string
  onPickTarget: (id: string) => void
}

function GameTable({ table, playerId, targets, targetId, onPickTarget }: GameTableProps) {
  const clockwise = table.direction === 'CLOCKWISE'
  const activePlayer = table.players.find((player) => player.telegramId === table.activePlayerId)
  const isMyTurn = table.activePlayerId === playerId
  const positions = new Map(table.players.map(({ position }, index) =>
    [position, seats[Math.round(index * seats.length / table.players.length)]],
  ))

  return (
    <section className="game-table-section" aria-label="Игровой стол">
      <div className="game-turn" role="status">
        <strong>{isMyTurn ? 'Ваш ход' : `Ходит: ${activePlayer?.name ?? '—'}`}</strong>
        {table.phase && <span>{phaseLabels[table.phase]}</span>}
      </div>
      <div className="game-table">
        <div className="game-table-center">
          <span className="game-direction-arrow" aria-hidden="true">{clockwise ? '↻' : '↺'}</span>
          <span>{clockwise ? 'По часовой стрелке' : 'Против часовой стрелки'}</span>
          <dl className="game-piles">
            <div><dt>Колода</dt><dd>{table.deckCount}</dd></div>
            <div><dt>Сброс</dt><dd>{table.discardCount}</dd></div>
          </dl>
        </div>
        <ol className="game-seats" aria-label="Рассадка игроков">
          {table.players.map((player) => {
            const [left, top] = positions.get(player.position)!
            const active = player.telegramId === table.activePlayerId
            const status = !player.isAlive ? 'Выбыл' : player.quarantined ? 'Карантин' : 'В игре'
            const validTarget = targets.some((target) => target.telegramId === player.telegramId)
            const label = (
              <>
                <span className="game-seat-name" title={player.name}>{player.name}{player.telegramId === playerId && ' (вы)'}</span>
                <span className="game-seat-status">
                  {player.quarantined && player.isAlive ? (
                    <span className="game-quarantine">
                      <span aria-hidden="true">▣</span> <span>Карантин</span>
                      {player.quarantineTurns !== undefined && (
                        <span className="game-quarantine-count" aria-label={`Осталось ходов: ${player.quarantineTurns}`}>
                          {player.quarantineTurns}
                        </span>
                      )}
                    </span>
                  ) : status}
                  {player.disconnected && ' · Офлайн'}
                </span>
              </>
            )
            return (
              <li
                key={player.telegramId}
                className={[
                  'game-seat', active && 'game-seat-active', validTarget && 'game-seat-target',
                  !player.isAlive && 'game-seat-eliminated',
                  validTarget && player.telegramId === targetId && 'game-seat-picked',
                ].filter(Boolean).join(' ')}
                style={{ left: `${left}%`, top: `${top}%` }}
                aria-current={active ? 'true' : undefined}
              >
                {validTarget ? (
                  <button
                    className="game-target-button"
                    type="button"
                    aria-label={`Выбрать цель: ${player.name}`}
                    aria-pressed={player.telegramId === targetId}
                    onClick={() => onPickTarget(player.telegramId)}
                  >
                    {label}
                  </button>
                ) : label}
              </li>
            )
          })}
        </ol>
        {table.barredDoors.map(({ seatA, seatB }) => {
          const a = positions.get(seatA)
          const b = positions.get(seatB)
          if (!a || !b) return null
          const label = `Заколоченная дверь между местами ${seatA + 1} и ${seatB + 1}`
          return (
            <span key={`${seatA}-${seatB}`} className="game-door-marker" role="img" aria-label={label} title={label}
              style={{ left: `${(a[0] + b[0]) / 2}%`, top: `${(a[1] + b[1]) / 2}%` }}>
              <span className="game-door-icon" aria-hidden="true" />
            </span>
          )
        })}
      </div>
      {table.barredDoors.length > 0 && (
        <p className="game-door-legend"><span className="game-door-icon" aria-hidden="true" /> Заколоченная дверь</p>
      )}
    </section>
  )
}

interface PrivatePanelsProps {
  hand: PrivateGameState
  revealed: boolean
  canPick: boolean
  selectedId?: string
  onToggle: () => void
  onPick: (id: string) => void
}

function PrivatePanels({ hand: { role, cards }, revealed, canPick, selectedId, onToggle, onPick }: PrivatePanelsProps) {
  return (
    <>
      <section className="game-role">
        <div>
          <h2>Ваша роль</h2>
          <p>{revealed ? roleLabels[role] : 'Скрыта'}</p>
        </div>
        <button className="btn btn-ghost btn-small" type="button" onClick={onToggle}>
          {revealed ? 'Скрыть роль и карты' : 'Показать роль и карты'}
        </button>
      </section>
      <section className="game-hand" aria-labelledby="game-hand-title">
        <div className="game-section-heading">
          <h2 id="game-hand-title">Ваши карты</h2>
          <span>{cards.length} на руке</span>
        </div>
        {revealed && (
          <ul className="game-hand-list">
            {cards.map((card) => {
              const { type, effect } = describeCard(card)
              return (
                <li className={`game-card${card.id === selectedId ? ' game-card-selected' : ''}`} key={card.id}>
                  <span className="game-card-type">{type}</span>
                  <h3>{card.title}</h3>
                  <p>{effect}</p>
                  {canPick && (
                    <button
                      className="btn btn-ghost btn-small game-card-pick"
                      type="button"
                      aria-label={`Выбрать карту: ${card.title}`}
                      aria-pressed={card.id === selectedId}
                      onClick={() => onPick(card.id)}
                    >
                      {card.id === selectedId ? 'Выбрана' : 'Выбрать'}
                    </button>
                  )}
                </li>
              )
            })}
          </ul>
        )}
      </section>
    </>
  )
}

interface GameScreenProps {
  roomCode: string
  roomName: string
  playerId: string
  connectionLabel: string
  table?: TableState
  privateState?: PrivateGameState
  connected: boolean
  exchangeRequest?: ExchangeRequest
  defenseRequest?: DefenseRequest
  reveal?: CardReveal
  expireDefense: (requestId: string) => void
  dismissReveal: (revealId: string) => void
  pendingCommand: boolean
  commandError?: string
  sendCommand: (command: TurnCommand) => void
  panicPlayed?: CardFace
  dismissPanic: () => void
  eliminated: GamePlayer[]
  disconnectedAt?: number
  recoveryError?: string
  retryRecovery: () => void
  exitRecovery: () => void
}

export function GameScreen({
  roomCode, roomName, playerId, connectionLabel, table, privateState, connected, exchangeRequest,
  defenseRequest, reveal, expireDefense, dismissReveal, pendingCommand, commandError, sendCommand,
  panicPlayed, dismissPanic, eliminated, disconnectedAt, recoveryError, retryRecovery, exitRecovery,
}: GameScreenProps) {
  const [revealedRole, setRevealedRole] = useState<PlayerRole>()
  const [selection, setSelection] = useState<{ phaseKey: string; cardId: string; targetId?: string }>()
  const [confirmVictory, setConfirmVictory] = useState(false)
  const board = useRef<HTMLDivElement>(null)
  const actions = useRef<HTMLElement>(null)
  const revealed = revealedRole !== undefined && revealedRole === privateState?.role
  const offline = (table?.players ?? []).filter(({ disconnected, isAlive, telegramId }) =>
    disconnected && isAlive && telegramId !== playerId).map((player) => ({
      id: player.telegramId, name: player.name,
      disconnectedAt: player.disconnectedAt && Number.isFinite(Date.parse(player.disconnectedAt))
        ? Date.parse(player.disconnectedAt) : undefined,
    }))
  if (!connected && disconnectedAt !== undefined) offline.unshift({ id: playerId, name: 'Вы', disconnectedAt })

  useEffect(() => {
    function hideHand() {
      if (document.visibilityState === 'hidden') {
        setRevealedRole(undefined)
        setSelection(undefined)
        setConfirmVictory(false)
      }
    }
    document.addEventListener('visibilitychange', hideHand)
    return () => document.removeEventListener('visibilitychange', hideHand)
  }, [])

  const phase = table?.phase
  const myTurn = table?.activePlayerId === playerId
  const phaseKey = `${table?.turnNumber}/${table?.activePlayerId}/${phase}`
  const selected = revealed && selection?.phaseKey === phaseKey ? selection : undefined
  const card = privateState?.cards.find(({ id }) => id === selected?.cardId)
  const self = table?.players.find(({ telegramId }) => telegramId === playerId)
  const activePlayer = table?.players.find(({ telegramId }) => telegramId === table.activePlayerId)
  const canAct = connected && !pendingCommand && !defenseRequest && Boolean(self?.isAlive)
  const panicActive = phase === 'AWAITING_PANIC'
  const panicChoice = panicActive && privateState?.panicChoice?.cardCode === table?.panicCard &&
    table?.panicResponders.includes(playerId) ? privateState?.panicChoice : undefined
  const panicTitle = (panicActive && table?.panicCard ? panicTitles[table.panicCard] : undefined) ?? panicPlayed?.title
  const canShowDeclaration = revealed && self?.isAlive && privateState?.role === 'THE_THING' && phase !== 'GAME_OVER'
  const canDeclare = canAct && !panicActive && privateState?.canDeclareVictory
  const isDraw = myTurn && phase === 'DRAW_CARD'
  const isPlay = myTurn && phase === 'PLAY_OR_DISCARD'
  const isOffer = myTurn && phase === 'EXCHANGE'
  const isReply = !myTurn && phase === 'WAITING_FOR_EXCHANGE_REPLY' && Boolean(
    table?.exchangeRecipientId === playerId || (exchangeRequest && exchangeRequest.fromPlayerId === table?.activePlayerId &&
    (exchangeRequest.turnNumber === undefined || exchangeRequest.turnNumber === table?.turnNumber)),
  )
  const permitted = (type: TurnCommand['event']) => privateState?.actions.find((action) => action.type === type)
  const play = permitted('PLAY_CARD')
  const discard = permitted('DISCARD_CARD')
  const offer = permitted('OFFER_EXCHANGE')
  const accept = permitted('ACCEPT_EXCHANGE')
  const draw = permitted('DRAW_CARD')
  const drawReady = canAct && isDraw && Boolean(draw) && privateState?.cards.length === 4 &&
    Boolean(table && (table.deckCount > 0 || table.discardCount > 0))
  const playPhaseReady = canAct && isPlay && privateState?.cards.length === 5
  const offerPhaseReady = canAct && isOffer && privateState?.cards.length === 4
  const replyPhaseReady = canAct && isReply && privateState?.cards.length === 4

  const playable = card && play && table && self && playPhaseReady && !self.quarantined && mayPlay(card, play)
    ? playTargets(table, self, card, play) : undefined
  const target = playable?.players.find(({ telegramId }) => telegramId === selected?.targetId)
  const recipient = table && self && isOffer ? exchangeTarget(table, self) : undefined
  const replyRecipient = table && activePlayer && isReply ? exchangeTarget(table, activePlayer) : undefined
  const canDiscard = Boolean(playPhaseReady && card && privateState && mayDiscard(card, privateState, discard))
  const canOffer = Boolean(offerPhaseReady && card && privateState && offer && recipient &&
    (offer.validTargetPlayerIds?.includes(recipient.telegramId) ?? true) && mayExchange(card, privateState, offer))
  const canReply = Boolean(replyPhaseReady && card && privateState && replyRecipient?.telegramId === playerId &&
    mayExchange(card, privateState, accept)) || Boolean(replyPhaseReady && card && privateState &&
      table?.exchangeRecipientId === playerId && accept && mayExchange(card, privateState, accept))

  function chooseTarget(targetId: string) {
    if (!selected || !playable?.players.some(({ telegramId }) => telegramId === targetId)) return
    if (selected.targetId !== targetId) hapticSelection()
    setSelection({ ...selected, targetId })
    actions.current?.scrollIntoView?.({ block: 'nearest' })
  }

  function respondToThreat(defenseCardId?: string) {
    if (!defenseRequest) return
    const { requestId, threat } = defenseRequest
    if (defenseCardId === undefined) {
      sendCommand({ event: 'ACCEPT_ACTION', data: { roomCode, requestId } })
    } else {
      sendCommand({
        event: threat === 'EXCHANGE' ? 'DEFEND_EXCHANGE' : 'DEFEND_ACTION',
        data: { roomCode, requestId, defenseCardId },
      })
    }
  }

  function playerName(id: string) {
    return table?.players.find(({ telegramId }) => telegramId === id)?.name ?? 'Участник'
  }

  return (
    <main className="screen game-screen">
      <header className="game-header">
        <div>
          <p className="game-connection">{connectionLabel}</p>
          <h1>{roomName}</h1>
        </div>
        <GameRules />
      </header>

      {(!connected || offline.length > 0) && (
        <ReconnectBanner players={offline} recovering={!connected} error={recoveryError} onRetry={retryRecovery} onExit={exitRecovery} />
      )}

      {panicTitle && (
        <section className="game-panic-banner">
          <div role="status">
            <strong>Паника · {panicTitle}</strong>
            {panicActive && !panicChoice && <p>Ожидаем решение участников.</p>}
          </div>
          {!panicActive && <button className="btn btn-ghost btn-small" type="button" onClick={dismissPanic}>Закрыть баннер</button>}
        </section>
      )}

      {eliminated?.length > 0 && (
        <div className="game-elimination-notice" role="status">
          {eliminated.map(({ telegramId, name, eliminationReason }) => (
            <p key={telegramId}>{telegramId === playerId ? 'Вы выбыли' : `${name} · Выбыл`}
              {eliminationReason && ` · ${eliminationLabels[eliminationReason]}`}</p>
          ))}
        </div>
      )}

      {table ? (
        <div ref={board}>
          <GameTable table={table} playerId={playerId} targets={playable?.players ?? []}
            targetId={target?.telegramId} onPickTarget={chooseTarget} />
        </div>
      ) : (
        <p className="game-waiting" role="status">Партия началась. Ожидаем рассадку игроков…</p>
      )}

      {privateState ? (
        <PrivatePanels
          hand={privateState}
          revealed={revealed}
          canPick={Boolean((playPhaseReady && (play || discard)) || (offerPhaseReady && offer) || replyPhaseReady)}
          selectedId={card?.id}
          onToggle={() => {
            setRevealedRole(revealed ? undefined : privateState.role)
            if (revealed) {
              setSelection(undefined)
              setConfirmVictory(false)
            }
          }}
          onPick={(cardId) => {
            if (selected?.cardId !== cardId) hapticSelection()
            setSelection({ phaseKey, cardId })
          }}
        />
      ) :
        <p className="game-waiting" role="status">Ожидаем вашу роль и карты…</p>}

      {canShowDeclaration && (
        <section className="game-actions" aria-label="Объявление Нечто">
          {confirmVictory ? (
            <>
              <p>Сервер проверит, остались ли люди в игре.</p>
              <div className="game-action-buttons">
                <button className="btn btn-primary" type="button" disabled={!canDeclare} onClick={() => {
                  setConfirmVictory(false)
                  if (canDeclare) sendCommand({ event: 'DECLARE_NO_HUMANS', data: { roomCode } })
                }}>Подтвердить объявление</button>
                <button className="btn btn-ghost" type="button" onClick={() => setConfirmVictory(false)}>Отмена</button>
              </div>
            </>
          ) : (
            <button className="btn btn-secondary" type="button" disabled={!canDeclare}
              onClick={() => setConfirmVictory(true)}>Объявить отсутствие людей</button>
          )}
        </section>
      )}

      {table && (
        <section ref={actions} className="game-actions" aria-label="Действия хода" aria-busy={pendingCommand}>
          {commandError && !defenseRequest && !panicChoice && <ErrorBanner inline message={commandError} />}
          {pendingCommand && <p role="status">Ожидаем ответ сервера…</p>}
          {!myTurn && !isReply && <p>Дождитесь своего хода.</p>}
          {isDraw && <p>Шаг 1 из 3 · Добор</p>}
          {isDraw && privateState && !draw && <p>Сервер ещё не разрешил добор карты.</p>}
          {isPlay && <p>Шаг 2 из 3 · Выберите карту для розыгрыша или сброса.</p>}
          {isOffer && <p>Шаг 3 из 3 · {recipient ? `Предложите карту игроку «${recipient.name}».` : 'Обмен заблокирован препятствием или нет доступного соседа.'}</p>}
          {isReply && <p>Игрок «{activePlayer?.name}» предлагает обмен. Выберите ответную карту.</p>}
          {myTurn && phase === 'WAITING_FOR_EXCHANGE_REPLY' && <p>Ожидаем ответ на предложение обмена.</p>}
          {playable?.required && (
            <p role="status">
              {target ? `Цель: ${target.name}` : playable.players.length ? 'Выберите подсвеченного игрока за столом.' : 'Допустимых целей нет.'}
            </p>
          )}
          <div className="game-action-buttons">
            {phase === 'DRAW_CARD' && (
              <button className="btn btn-primary" type="button" disabled={!drawReady} onClick={() => {
                if (drawReady) sendCommand({ event: 'DRAW_CARD', data: { roomCode } })
              }}>Взять карту</button>
            )}
            {isPlay && (
              <>
                {playable?.required && playable.players.length > 0 && !target && (
                  <button className="btn btn-secondary" type="button" onClick={() => {
                    board.current?.querySelector<HTMLButtonElement>('.game-target-button')?.focus()
                  }}>Выбрать цель</button>
                )}
                <button className="btn btn-primary" type="button" disabled={!playable || (playable.required && !target)} onClick={() => {
                  if (card && playable && (!playable.required || target)) {
                    sendCommand({ event: 'PLAY_CARD', data: { roomCode, cardId: card.id, targetPlayerId: target?.telegramId } })
                  }
                }}>Сыграть</button>
                <button className="btn btn-secondary" type="button" disabled={!canDiscard} onClick={() => {
                  if (canDiscard && card) sendCommand({ event: 'DISCARD_CARD', data: { roomCode, cardId: card.id } })
                }}>Сбросить</button>
              </>
            )}
            {isOffer && (
              <button className="btn btn-primary" type="button" disabled={!canOffer} onClick={() => {
                if (canOffer && card && recipient) {
                  sendCommand({ event: 'OFFER_EXCHANGE', data: { roomCode, cardId: card.id, targetPlayerId: recipient.telegramId } })
                }
              }}>Предложить обмен</button>
            )}
            {isReply && (
              <button className="btn btn-primary" type="button" disabled={!canReply} onClick={() => {
                if (canReply && card) sendCommand({ event: 'ACCEPT_EXCHANGE', data: { roomCode, cardId: card.id } })
              }}>Принять обмен</button>
            )}
          </div>
        </section>
      )}

      {connected && (defenseRequest ? (
        <DefenseDialog
          key={defenseRequest.requestId}
          request={defenseRequest}
          fromName={playerName(defenseRequest.fromPlayerId)}
          hand={privateState?.cards ?? []}
          connected={connected}
          pending={pendingCommand}
          error={commandError}
          onRespond={respondToThreat}
          onExpire={expireDefense}
        />
      ) : panicChoice && privateState && table ? (
        <PanicDialog key={panicChoice.requestId} choice={panicChoice} hand={privateState} players={table.players}
          blocked={!canAct} error={commandError}
          onSubmit={(choice) => sendCommand({ event: 'RESOLVE_PANIC', data: { ...choice, roomCode, panicId: panicChoice.requestId } })} />
      ) : reveal && (
        <CardRevealDialog key={reveal.revealId} reveal={reveal} playerName={playerName(reveal.playerId)} onDismiss={dismissReveal} />
      ))}
    </main>
  )
}
