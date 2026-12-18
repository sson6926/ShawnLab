import { useQuery, useQueryClient } from '@tanstack/react-query'
import { createContext, useCallback, useContext, useEffect, useState, type ReactNode } from 'react'
import { sessionExpired } from '../../shared/api/client'
import { getUser, type User } from './api'

export const currentUserKey = ['current-user'] as const
const key = currentUserKey
const privateQueries = { predicate: (query: { queryKey: readonly unknown[] }) => query.queryKey[0] !== key[0] }

const SessionContext = createContext<{
  user: User | null | undefined
  pending: boolean
  error: Error | null
  notice: string
  reload: () => void
  setUser: (user: User) => void
  endSession: (message?: string) => void
} | null>(null)

export function SessionProvider({ children }: { children: ReactNode }) {
  const client = useQueryClient()
  const query = useQuery({ queryKey: key, queryFn: ({ signal }) => getUser(signal), retry: false })
  const [notice, setNotice] = useState('')

  const endSession = useCallback((message = '') => {
    void client.cancelQueries({ queryKey: key })
    client.setQueryData(key, null)
    client.removeQueries(privateQueries)
    setNotice(message)
  }, [client])

  useEffect(() => {
    const expire = () => endSession('Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.')
    sessionExpired.addEventListener('expired', expire)
    return () => sessionExpired.removeEventListener('expired', expire)
  }, [endSession])

  useEffect(() => {
    if (query.data === null) client.removeQueries(privateQueries)
  }, [client, query.data])

  function setUser(user: User) {
    void client.cancelQueries({ queryKey: key })
    if (client.getQueryData<User>(key)?.id !== user.id) client.removeQueries(privateQueries)
    client.setQueryData(key, user)
    setNotice('')
  }

  return <SessionContext.Provider value={{
    user: query.data, pending: query.isPending, error: query.error, notice,
    reload: () => void query.refetch(), setUser, endSession,
  }}>{children}</SessionContext.Provider>
}

export function useSession() {
  const session = useContext(SessionContext)
  if (!session) throw new Error('SessionProvider is required')
  return session
}
