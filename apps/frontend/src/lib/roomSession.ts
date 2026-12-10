import { ROOM_CODE_PATTERN } from '../types/room'

function key(telegramId: string) {
  return `nechto:room:${telegramId}`
}

export function getSavedRoom(telegramId: string): string | undefined {
  try {
    const code = window.localStorage.getItem(key(telegramId))
    if (code && ROOM_CODE_PATTERN.test(code)) return code
  } catch {
    // Storage can be unavailable in some WebViews.
  }
}

export function saveRoom(telegramId: string, code: string | undefined) {
  try {
    if (code) window.localStorage.setItem(key(telegramId), code)
    else window.localStorage.removeItem(key(telegramId))
  } catch {
    // The current session can continue without persistence.
  }
}
