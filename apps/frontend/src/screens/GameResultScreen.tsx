import { eliminationLabels, roleLabels } from '../lib/gameLabels'
import type { GameResult } from '../types/game'
import './GameScreen.css'

const winners: Record<GameResult['winnerTeam'], string> = {
  HUMANS: 'Победили люди',
  THE_THING: 'Победило Нечто',
  THE_THING_AND_INFECTED: 'Победили Нечто и заражённые',
}

const conditions: Record<GameResult['victoryCondition'], string> = {
  THE_THING_ELIMINATED: 'Нечто выбыло из игры.',
  ALL_SURVIVORS_INFECTED: 'Среди выживших не осталось людей.',
  THE_THING_LAST_SURVIVOR: 'Нечто осталось единственным выжившим.',
}

export function GameResultScreen({ result, playerId, onExit, leaving, error }: {
  result: GameResult
  playerId: string
  onExit: () => void
  leaving: boolean
  error: string | null
}) {
  return (
    <main className="screen game-screen">
      <header className="game-header">
        <div>
          <p className="game-connection">Партия завершена</p>
          <h1>{winners[result.winnerTeam]}</h1>
          <p>{conditions[result.victoryCondition]}</p>
        </div>
      </header>
      <section className="game-hand" aria-labelledby="result-roles">
        <h2 id="result-roles">Роли игроков</h2>
        <ul className="game-hand-list">
          {result.players.map((player) => (
            <li className="game-card" key={player.telegramId}>
              <h3>{player.name}{player.telegramId === playerId && ' (вы)'}</h3>
              <p>{roleLabels[player.role]} · {player.isAlive ? 'В игре' : 'Выбыл'}</p>
              {player.eliminationReason && <p>{eliminationLabels[player.eliminationReason]}</p>}
              {result.winnerPlayerIds.includes(player.telegramId) && <strong className="game-card-type">Победитель</strong>}
            </li>
          ))}
        </ul>
      </section>
      {error && <ErrorBanner inline message={error} />}
      <button className="btn btn-primary" type="button" disabled={leaving} onClick={onExit}>
        {leaving ? 'Выходим…' : 'Выйти из партии'}
      </button>
    </main>
  )
}
import { ErrorBanner } from '../components/ErrorBanner'
