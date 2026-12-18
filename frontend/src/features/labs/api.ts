import { useQuery } from '@tanstack/react-query'
import { api } from '../../shared/api/client'

export type Difficulty = 'BEGINNER' | 'INTERMEDIATE' | 'ADVANCED'
export type LabStatus = 'REQUESTED' | 'PROVISIONING' | 'READY' | 'RESETTING' | 'FAILED' | 'TERMINATING' | 'TERMINATED'

export interface Lab {
  slug: string
  title: string
  description: string | null
  difficulty: Difficulty
}

export interface LabDetail {
  lab: Lab
  introduction: string | null
  durationSeconds: number
  steps: { title: string; instruction: string; hint: string | null }[]
}

export interface LabSession {
  id: string
  slug: string
  status: LabStatus
  generation: number
  expiresAt: string | null
  failureCode: string | null
}

export interface Submission {
  id: string
  status: 'PENDING' | 'PASSED' | 'FAILED' | 'ERROR'
  generation: number
  createdAt: string
}

export const difficulties: Record<Difficulty, string> = {
  BEGINNER: 'Cơ bản', INTERMEDIATE: 'Trung cấp', ADVANCED: 'Nâng cao',
}

export const labPath = (slug: string) => `/labs/${encodeURIComponent(slug)}`
export const sessionPath = (id: string) => `/lab-sessions/${encodeURIComponent(id)}`
export const activeSessionKey = ['labs', 'active-session'] as const

async function getActiveSession(signal: AbortSignal) {
  return (await api<LabSession | undefined>('/lab-sessions/active', { signal })) ?? null
}

export function useActiveSession(poll = false) {
  return useQuery({
    queryKey: activeSessionKey,
    queryFn: ({ signal }) => getActiveSession(signal),
    refetchInterval: ({ state }) => {
      if (!poll || !state.data || state.data.status === 'TERMINATED') return false
      return state.data.status === 'READY' ? 4000 : 1800
    },
  })
}
