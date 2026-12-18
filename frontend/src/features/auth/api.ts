import { api, ApiError } from '../../shared/api/client'

export type UserStatus = 'ACTIVE' | 'SUSPENDED' | 'DEACTIVATED'

export interface User {
  id: string
  username: string
  email: string
  displayName: string
  avatarUrl: string | null
  status: UserStatus
  emailVerified: boolean
  lastLoginAt: string | null
  createdAt: string
  updatedAt: string
  roles: string[]
}

export type Credentials = { username: string; password: string }
export type Registration = Credentials & { displayName: string; email: string }

export async function getUser(signal: AbortSignal) {
  try {
    return await api<User>('/users/me', { signal, public: true })
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) return null
    throw error
  }
}

export function login(body: Credentials) {
  return api<User>('/auth/login', { method: 'POST', body, public: true })
}

export function register(body: Registration) {
  return api<User>('/auth/register', { method: 'POST', body, public: true })
}

export function logout() {
  return api<void>('/auth/logout', { method: 'POST' })
}
