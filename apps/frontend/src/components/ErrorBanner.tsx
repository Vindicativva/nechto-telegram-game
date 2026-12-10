import { useEffect } from 'react'
import { hapticNotification } from '../lib/telegram'

interface ErrorBannerProps {
  message: string
  onDismiss?: () => void
  inline?: boolean
}

/** A short-lived, non-blocking notification for recoverable API errors. */
export function ErrorBanner({ message, onDismiss, inline = false }: ErrorBannerProps) {
  useEffect(() => hapticNotification('error'), [message])
  useEffect(() => {
    if (!onDismiss) return undefined
    const timeout = window.setTimeout(onDismiss, 5_000)
    return () => window.clearTimeout(timeout)
  }, [message, onDismiss])

  return (
    <div className={inline ? 'toast-error inline-error' : 'toast toast-error'} role="alert">
      <span>{message}</span>
      {onDismiss && (
        <button className="toast-close" type="button" onClick={onDismiss} aria-label="Закрыть уведомление">
          ×
        </button>
      )}
    </div>
  )
}
