import { API_URL } from '../config'
import type { TelegramIdentity } from '../lib/telegram'
import type { CreateRoomRequest, Room } from '../types/room'
import { NetworkError, readApiError } from './errors'

function authHeaders(identity: TelegramIdentity): Record<string, string> {
  const headers: Record<string, string> = {
    'X-Telegram-Id': identity.telegramId,
  }
  if (identity.username) {
    headers['X-Telegram-Username'] = identity.username
  }
  return headers
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  let response: Response
  try {
    response = await fetch(`${API_URL}${path}`, init)
  } catch {
    throw new NetworkError()
  }

  const body: unknown = await response.json().catch(() => undefined)
  if (response.ok && body !== undefined) return body as T
  throw readApiError(response.status, body)
}

export async function createRoom(
  identity: TelegramIdentity,
  body: CreateRoomRequest,
): Promise<Room> {
  return request<Room>('/api/v1/rooms', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...authHeaders(identity),
    },
    body: JSON.stringify({ ...body, displayName: identity.displayName }),
  })
}

export async function getRoom(code: string, signal?: AbortSignal): Promise<Room> {
  return request<Room>(`/api/v1/rooms/${encodeURIComponent(code)}`, signal ? { signal } : undefined)
}

export async function joinRoom(identity: TelegramIdentity, code: string): Promise<Room> {
  return request<Room>(`/api/v1/rooms/${encodeURIComponent(code)}/join`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...authHeaders(identity),
    },
    body: JSON.stringify({ displayName: identity.displayName }),
  })
}

export async function startGame(identity: TelegramIdentity, code: string): Promise<Room> {
  return request<Room>(`/api/v1/rooms/${encodeURIComponent(code)}/start`, {
    method: 'POST',
    headers: authHeaders(identity),
  })
}

export async function leaveRoom(identity: TelegramIdentity, code: string): Promise<Room> {
  return request<Room>(`/api/v1/rooms/${encodeURIComponent(code)}/leave`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...authHeaders(identity),
    },
    body: JSON.stringify({}),
  })
}
