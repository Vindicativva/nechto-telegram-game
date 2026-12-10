import { useEffect, useMemo, useState } from 'react'
import { ApiError, getErrorMessage } from './api/errors'
import { getRoom } from './api/rooms'
import { Button } from './components/Button'
import { ErrorBanner } from './components/ErrorBanner'
import { TelegramGate } from './components/TelegramGate'
import { getSavedRoom, saveRoom } from './lib/roomSession'
import { getTelegramAuthentication, getTelegramIdentity, initTelegramWebApp } from './lib/telegram'
import { CreateRoomScreen } from './screens/CreateRoomScreen'
import { HomeScreen } from './screens/HomeScreen'
import { JoinRoomScreen } from './screens/JoinRoomScreen'
import { LobbyScreen } from './screens/LobbyScreen'
import type { Room } from './types/room'
import './App.css'

type ScreenState =
  | { kind: 'home' }
  | { kind: 'create' }
  | { kind: 'join' }
  | { kind: 'resume'; code: string; error?: string; expired?: boolean }
  | { kind: 'lobby'; room: Room }

function App() {
  const identity = useMemo(() => getTelegramIdentity(), [])
  const telegramAuthentication = useMemo(() => getTelegramAuthentication(), [])
  const [screen, setScreen] = useState<ScreenState>(() => {
    const code = identity && getSavedRoom(identity.telegramId)
    return code ? { kind: 'resume', code } : { kind: 'home' }
  })
  const telegramId = identity?.telegramId
  const resumeCode = screen.kind === 'resume' && !screen.error ? screen.code : undefined

  useEffect(() => {
    initTelegramWebApp()
  }, [])

  useEffect(() => {
    if (!resumeCode || !telegramId) return
    const abort = new AbortController()
    const unavailable = () => {
      saveRoom(telegramId, undefined)
      setScreen({ kind: 'resume', code: resumeCode, expired: true, error: 'Прошлая комната больше недоступна.' })
    }
    getRoom(resumeCode, abort.signal).then((room) => {
      if (abort.signal.aborted) return
      if (room.status === 'ARCHIVED' || !room.players.some((player) => player.telegramId === telegramId)) {
        unavailable()
        return
      }
      setScreen({ kind: 'lobby', room })
    }).catch((error: unknown) => {
      if (abort.signal.aborted) return
      if (error instanceof ApiError && [403, 404, 410].includes(error.status)) unavailable()
      else setScreen({ kind: 'resume', code: resumeCode, error: getErrorMessage(error) })
    })
    return () => abort.abort()
  }, [resumeCode, telegramId])

  if (!identity) {
    return <TelegramGate />
  }

  function enterRoom(room: Room) {
    if (telegramId) saveRoom(telegramId, room.code)
    setScreen({ kind: 'lobby', room })
  }

  function returnHome() {
    if (telegramId) saveRoom(telegramId, undefined)
    setScreen({ kind: 'home' })
  }

  switch (screen.kind) {
    case 'home':
      return (
        <HomeScreen
          onCreate={() => setScreen({ kind: 'create' })}
          onJoin={() => setScreen({ kind: 'join' })}
        />
      )

    case 'create':
      return (
        <CreateRoomScreen
          identity={identity}
          onBack={() => setScreen({ kind: 'home' })}
          onCreated={enterRoom}
        />
      )

    case 'join':
      return (
        <JoinRoomScreen
          identity={identity}
          onBack={() => setScreen({ kind: 'home' })}
          onJoined={enterRoom}
        />
      )

    case 'resume':
      return (
        <main className="screen">
          <h1 className="title title-small">Возвращение в комнату</h1>
          {screen.error ? <ErrorBanner inline message={screen.error} /> : <p role="status">Восстанавливаем комнату…</p>}
          <div className="actions">
            {screen.error && !screen.expired && (
              <Button variant="primary" onClick={() => setScreen({ kind: 'resume', code: screen.code })}>Повторить</Button>
            )}
            <Button variant="ghost" onClick={returnHome}>В меню</Button>
          </div>
        </main>
      )

    case 'lobby':
      return (
        <LobbyScreen
          identity={identity}
          initialRoom={screen.room}
          initData={telegramAuthentication?.initData}
          onLeave={returnHome}
        />
      )
  }
}

export default App
