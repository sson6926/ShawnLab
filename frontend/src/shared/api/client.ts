const messages: Record<string, string> = {
  INVALID_CREDENTIALS: 'Tên đăng nhập hoặc mật khẩu không đúng.',
  AUTHENTICATION_REQUIRED: 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.',
  ACCESS_DENIED: 'Bạn không có quyền thực hiện thao tác này.',
  INVALID_CSRF_TOKEN: 'Phiên biểu mẫu đã hết hạn. Vui lòng thử lại.',
  USER_NOT_FOUND: 'Không tìm thấy người dùng.',
  USERNAME_ALREADY_IN_USE: 'Tên đăng nhập đã được sử dụng.',
  EMAIL_ALREADY_IN_USE: 'Email đã được sử dụng.',
  INCORRECT_CURRENT_PASSWORD: 'Mật khẩu hiện tại không đúng.',
  UNKNOWN_ROLE: 'Vai trò không hợp lệ.',
  DEFAULT_ROLE_UNAVAILABLE: 'Dịch vụ đăng ký hiện chưa sẵn sàng.',
  LAB_SLUG_EXISTS: 'Đường dẫn bài lab đã được sử dụng.',
}

const statusMessages: Record<number, string> = {
  400: 'Dữ liệu gửi lên chưa hợp lệ.',
  401: messages.AUTHENTICATION_REQUIRED,
  403: messages.ACCESS_DENIED,
  404: 'Không tìm thấy dữ liệu.',
  409: 'Trạng thái đã thay đổi. Hãy kiểm tra lại và thử lại.',
  503: 'Dịch vụ hiện chưa sẵn sàng. Vui lòng thử lại sau.',
}

export class ApiError extends Error {
  constructor(readonly status: number, readonly code?: string, readonly detail?: string) {
    super((code && messages[code]) || statusMessages[status] || `Yêu cầu thất bại (HTTP ${status}).`)
  }
}

export const sessionExpired = new EventTarget()

type RequestOptions = {
  method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'
  body?: object
  signal?: AbortSignal
  public?: boolean
}

export async function api<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const { method = 'GET', body, signal } = options
  const headers = new Headers({ Accept: 'application/json, application/problem+json' })

  try {
    if (method !== 'GET') {
      const csrf = await api<{ headerName: string; token: string }>('/auth/csrf', { signal, public: options.public })
      if (!csrf?.headerName || !csrf.token) throw new Error('Phản hồi CSRF không hợp lệ.')
      headers.set(csrf.headerName, csrf.token)
    }
    if (body !== undefined) headers.set('Content-Type', 'application/json')

    const response = await fetch(`/api/v1${path}`, {
      method, headers, body: body === undefined ? undefined : JSON.stringify(body),
      signal, credentials: 'same-origin', cache: 'no-store',
    })
    if (response.status === 401 && !options.public) sessionExpired.dispatchEvent(new Event('expired'))
    if (response.status === 204) return undefined as T

    const mediaType = response.headers.get('content-type')?.split(';')[0].trim().toLowerCase()
    const isJson = mediaType === 'application/json' || mediaType?.endsWith('+json')
    if (!response.ok) {
      const problem = isJson ? await response.json().catch(() => null) : null
      throw new ApiError(response.status, problem?.code, problem?.detail)
    }
    if (!isJson) throw new Error('Backend trả về dữ liệu khác JSON. Kiểm tra cấu hình proxy /api.')
    return await response.json() as T
  } catch (error) {
    if (error instanceof SyntaxError) throw new Error('Backend trả về JSON không hợp lệ.')
    if (error instanceof TypeError && !signal?.aborted) throw new Error('Không kết nối được với dịch vụ. Vui lòng thử lại.')
    throw error
  }
}

export function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : 'Đã xảy ra lỗi. Vui lòng thử lại.'
}
