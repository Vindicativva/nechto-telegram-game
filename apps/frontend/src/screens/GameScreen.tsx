import { useEffect, useState } from 'react'
import { GameRules } from '../components/GameRules'
import { describeCard } from '../lib/cardReference'
import type { PlayerRole, PrivateGameState, TableState, TurnPhase } from '../types/game'
import './GameScreen.css'

const roles: Record<PlayerRole, string> = {
  HUMAN: 'Человек',
  INFECTED: 'Заражённый',
  THE_THING: 'Нечто',
}

const phaseLabels: Record<TurnPhase, string> = {
  DRAW_CARD: 'Добор карты',
  PLAY_OR_DISCARD: 'Розыгрыш или сброс',
  EXCHANGE: 'Обмен картами',
  WAITING_FOR_EXCHANGE_REPLY: 'Ожидание ответа на обмен',
}

// Clockwise seats around the table, with space for labels at phone widths.
const seats = [
  [50, 8], [84, 8], [84, 29], [84, 50], [84, 71], [84, 92],
  [50, 92], [16, 92], [16, 71], [16, 50], [16, 29], [16, 8],
]

function GameTable({ table, playerId }: { table: TableState; playerId: string }) {
  const clockwise = table.direction === 'CLOCKWISE'
  const activePlayer = table.players.find((player) => player.telegramId === table.activePlayerId)
  const isMyTurn = table.activePlayerId === playerId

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
          {table.players.map((player, index) => {
            const [left, top] = seats[Math.round(index * seats.length / table.players.length)]
            const active = player.telegramId === table.activePlayerId
            const status = !player.isAlive ? 'Выбыл' : player.quarantined ? 'Карантин' : 'В игре'
            return (
              <li
                key={player.telegramId}
                className={`game-seat${active ? ' game-seat-active' : ''}`}
                style={{ left: `${left}%`, top: `${top}%` }}
                aria-current={active ? 'true' : undefined}
              >
                <span className="game-seat-name" title={player.name}>{player.name}{player.telegramId === playerId && ' (вы)'}</span>
                <span className="game-seat-status">
                  {status}{player.disconnected && ' · Офлайн'}
                </span>
              </li>
            )
          })}
        </ol>
      </div>
    </section>
  )
}

function PrivatePanels({ role, cards }: PrivateGameState) {
  const [revealed, setRevealed] = useState(false)

  useEffect(() => {
    function hideRole() {
      if (document.visibilityState === 'hidden') setRevealed(false)
    }
    document.addEventListener('visibilitychange', hideRole)
    return () => document.removeEventListener('visibilitychange', hideRole)
  }, [])

  return (
    <>
      <section className="game-role">
        <div>
          <h2>Ваша роль</h2>
          <p>{revealed ? roles[role] : 'Скрыта'}</p>
        </div>
        <button className="btn btn-ghost btn-small" type="button" onClick={() => setRevealed(!revealed)}>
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
                <li className="game-card" key={card.id}>
                  <span className="game-card-type">{type}</span>
                  <h3>{card.title}</h3>
                  <p>{effect}</p>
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
  roomName: string
  playerId: string
  connectionLabel: string
  table?: TableState
  privateState?: PrivateGameState
}

export function GameScreen({ roomName, playerId, connectionLabel, table, privateState }: GameScreenProps) {
  const myTurn = table?.activePlayerId === playerId

  return (
    <main className="screen game-screen">
      <header className="game-header">
        <div>
          <p className="game-connection">{connectionLabel}</p>
          <h1>{roomName}</h1>
        </div>
        <GameRules />
      </header>

      {table ? <GameTable table={table} playerId={playerId} /> : (
        <p className="game-waiting" role="status">Партия началась. Ожидаем рассадку игроков…</p>
      )}

      {privateState ? <PrivatePanels key={privateState.role} {...privateState} /> :
        <p className="game-waiting" role="status">Ожидаем вашу роль и карты…</p>}

      {table && (
        <section className="game-actions" aria-label="Действия хода">
          <p>{myTurn ? 'Действия хода пока недоступны на сервере.' : 'Дождитесь своего хода.'}</p>
          <div className="game-action-buttons">
            <button className="btn btn-secondary" type="button" disabled>Взять карту</button>
            <button className="btn btn-secondary" type="button" disabled>Сыграть или сбросить</button>
            <button className="btn btn-secondary" type="button" disabled>Обменяться</button>
          </div>
        </section>
      )}
    </main>
  )
}
