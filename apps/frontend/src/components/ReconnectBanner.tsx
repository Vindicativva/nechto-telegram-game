import { useEffect, useState } from 'react'
import { Button } from './Button'
import { ErrorBanner } from './ErrorBanner'

const RECONNECT_WINDOW_MS = 5 * 60 * 1000

interface OfflinePlayer {
  id: string
  name: string
  disconnectedAt?: number
}

export function ReconnectBanner({ players, recovering, error, onRetry, onExit }: {
  players: OfflinePlayer[]
  recovering: boolean
  error?: string
  onRetry: () => void
  onExit: () => void
}) {
  const [now, setNow] = useState(Date.now)
  useEffect(() => {
    const timer = window.setInterval(() => setNow(Date.now()), 1_000)
    return () => window.clearInterval(timer)
  }, [])

  return (
    <section className="game-reconnect" aria-label="Переподключение">
      <div role="status">
        <strong>{recovering ? 'Восстанавливаем соединение с партией' : 'Ожидаем переподключения игроков'}</strong>
        {recovering && <p>Игровые действия будут доступны после получения стола и руки.</p>}
      </div>
      {players.length > 0 && (
        <ul>
          {players.map(({ id, name, disconnectedAt }) => {
            const seconds = disconnectedAt === undefined ? undefined : Math.max(0,
              Math.min(300, Math.ceil((disconnectedAt + RECONNECT_WINDOW_MS - now) / 1000)))
            const clock = seconds === undefined ? 'До 5 минут' : seconds === 0 ? 'Ожидаем подтверждение сервера' :
              `${String(Math.floor(seconds / 60)).padStart(2, '0')}:${String(seconds % 60).padStart(2, '0')}`
            return (
              <li key={id}><span>{name}</span><span className="game-reconnect-time">{clock}</span></li>
            )
          })}
        </ul>
      )}
      {error && <ErrorBanner inline message={error} />}
      {recovering && (
        <div className="game-action-buttons">
          {error && <Button variant="secondary" onClick={onRetry}>Повторить восстановление</Button>}
          <Button variant="ghost" onClick={onExit}>В меню</Button>
        </div>
      )}
    </section>
  )
}
