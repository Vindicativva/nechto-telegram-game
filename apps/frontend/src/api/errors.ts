export interface ApiErrorBody {
  code: string
  message: string
  details?: { field: string; issue: string }[]
}

export class ApiError extends Error {
  readonly status: number
  readonly code: string
  readonly details: { field: string; issue: string }[]

  constructor(status: number, body: ApiErrorBody) {
    super(body.message)
    this.name = 'ApiError'
    this.status = status
    this.code = body.code
    this.details = body.details ?? []
  }
}

export class NetworkError extends Error {
  constructor() {
    super('Не удалось подключиться к серверу. Проверьте соединение и попробуйте снова.')
    this.name = 'NetworkError'
  }
}

export const UNKNOWN_ERROR_MESSAGE = 'Не удалось выполнить действие. Попробуйте ещё раз.'
const SERVER_ERROR_MESSAGE = 'Сервер временно недоступен. Попробуйте ещё раз.'

function record(value: unknown): Record<string, unknown> | undefined {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    ? value as Record<string, unknown> : undefined
}

/** Normalizes HTTP errors and both supported STOMP error envelopes. */
export function readApiError(status: number, body: unknown): ApiError {
  const frame = record(body)
  const data = frame?.event === 'ERROR' ? record(frame.data) : frame
  const error = record(data?.error) ?? data
  const errorStatus = typeof frame?.status === 'number' ? frame.status : status
  const code = typeof error?.code === 'string' ? error.code :
    typeof data?.error === 'string' ? data.error : 'UNKNOWN'
  const details = Array.isArray(error?.details) ? error.details.flatMap((item) => {
    const detail = record(item)
    return typeof detail?.field === 'string' && typeof detail.issue === 'string'
      ? [{ field: detail.field, issue: detail.issue }] : []
  }) : []
  const message = typeof error?.message === 'string' && error.message.trim() ? error.message : UNKNOWN_ERROR_MESSAGE
  return new ApiError(errorStatus, { code, message, details })
}

export function getErrorMessage(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.status >= 500 || error.code === 'INTERNAL_SERVER_ERROR') return SERVER_ERROR_MESSAGE
    if (error.code === 'VALIDATION_ERROR' && error.details.length) {
      return error.details.map(({ issue }) => issue).join(' · ')
    }
    return error.message
  }
  return error instanceof NetworkError ? error.message : UNKNOWN_ERROR_MESSAGE
}
