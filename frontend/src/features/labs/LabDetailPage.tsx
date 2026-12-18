import { ArrowLeftOutlined, ClockCircleOutlined, PlayCircleOutlined } from '@ant-design/icons'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Alert, App, Button, Collapse, Space, Tag } from 'antd'
import { useEffect, useState } from 'react'
import { Link, useParams } from 'react-router-dom'
import { api, ApiError } from '../../shared/api/client'
import { Busy, RequestError } from '../../shared/ui/Feedback'
import type { User } from '../auth/api'
import { currentUserKey, useSession } from '../auth/session'
import TerminalPanel from '../terminal/TerminalPanel'
import { activeSessionKey, labPath, sessionPath, useActiveSession, type LabDetail, type LabSession, type Submission } from './api'
import { DifficultyTag } from './LabCatalogPage'

const statusLabels: Record<LabSession['status'], string> = {
  REQUESTED: 'Đang chờ cấp môi trường', PROVISIONING: 'Đang khởi tạo môi trường', READY: 'Sẵn sàng',
  RESETTING: 'Đang khởi tạo lại', FAILED: 'Cấp môi trường thất bại', TERMINATING: 'Đang dọn môi trường',
  TERMINATED: 'Đã kết thúc lab',
}

const failureLabels: Record<string, string> = {
  CAPACITY_TIMEOUT: 'Đã hết thời gian chờ tài nguyên.',
  PROVISION_TIMEOUT: 'Môi trường không khởi tạo kịp.',
  TARGET_UNAVAILABLE: 'Node của phiên không còn sẵn sàng.',
  RESET_TIMEOUT: 'Môi trường không khởi tạo lại kịp.',
  ENVIRONMENT_EXPIRED: 'Phiên lab đã hết thời hạn.',
}

const results = {
  PENDING: { type: 'info', text: 'Đang chấm bài…' },
  PASSED: { type: 'success', text: 'Đạt' },
  FAILED: { type: 'warning', text: 'Chưa đạt. Hãy kiểm tra hướng dẫn và nộp lại.' },
  ERROR: { type: 'error', text: 'Lỗi khi chấm. Bạn có thể nộp lại khi môi trường sẵn sàng.' },
} as const

function submissionId(id: string, next?: string | null) {
  const key = `shawnlab-submission-${id}`
  try {
    if (next === null) sessionStorage.removeItem(key)
    else if (next) sessionStorage.setItem(key, next)
    return sessionStorage.getItem(key)
  } catch {
    return null
  }
}

function useExpired(expiresAt?: string | null) {
  const deadline = expiresAt ? Date.parse(expiresAt) : 0
  const [, setTick] = useState(0)
  useEffect(() => {
    if (deadline <= Date.now()) return
    const timer = window.setTimeout(() => setTick((previous) => previous + 1), deadline - Date.now())
    return () => window.clearTimeout(timer)
  }, [deadline])
  return deadline <= Date.now()
}

function LabWorkspace({ slug }: { slug: string }) {
  const client = useQueryClient()
  const { user } = useSession()
  const { modal } = App.useApp()
  const activeQuery = useActiveSession()
  const active = activeQuery.data?.status === 'TERMINATED' ? null : activeQuery.data
  const [lastSession, setLastSession] = useState<LabSession>()
  const [attempt, setAttempt] = useState<{ sessionId: string; id: string | null }>()
  const detail = useQuery({ queryKey: ['labs', 'detail', slug], queryFn: ({ signal }) => api<LabDetail>(labPath(slug), { signal }) })

  const ownActive = active?.slug === slug ? active : undefined
  useEffect(() => {
    if (ownActive) setLastSession(ownActive)
  }, [ownActive])

  const finalSession = useQuery({
    queryKey: ['labs', 'last-session', lastSession?.id],
    queryFn: ({ signal }) => api<LabSession>(sessionPath(lastSession!.id), { signal }),
    enabled: Boolean(lastSession && !ownActive && activeQuery.isSuccess),
    refetchInterval: ({ state }) => state.data && state.data.status !== 'TERMINATED' ? 1800 : false,
  })
  const session = ownActive ?? finalSession.data ?? lastSession
  const otherSession = active && active.slug !== slug ? active : undefined
  const expired = useExpired(session?.expiresAt)
  const ready = Boolean(ownActive?.status === 'READY' && !expired)
  const savedId = session ? (attempt?.sessionId === session.id ? attempt.id : submissionId(session.id)) : null
  const resultKey = ['labs', 'submission', session?.id, savedId] as const
  const result = useQuery({
    queryKey: resultKey, enabled: Boolean(session && savedId),
    queryFn: ({ signal }) => api<Submission>(`${sessionPath(session!.id)}/submissions/${encodeURIComponent(savedId!)}`, { signal }),
    refetchInterval: ({ state }) => state.data?.status === 'PENDING' ? 1800 : false,
  })

  useEffect(() => {
    if (session && result.error instanceof ApiError && result.error.status === 404) {
      submissionId(session.id, null)
      setAttempt({ sessionId: session.id, id: null })
    }
  }, [result.error, session])

  const action = useMutation({
    mutationFn: async (type: 'start' | 'finish' | 'submit') => {
      if (type === 'submit' && ownActive) {
        const id = ownActive.id
        const data = await api<Submission>(`${sessionPath(id)}/submissions`, { method: 'POST' })
        if (client.getQueryData<User>(currentUserKey)?.id !== user?.id) return
        submissionId(id, data.id)
        client.setQueryData(['labs', 'submission', id, data.id], data)
        setAttempt({ sessionId: id, id: data.id })
        return
      }
      if (type !== 'start' && !ownActive) return
      const updated = type === 'start'
        ? await api<LabSession>(`${labPath(slug)}/sessions`, { method: 'POST' })
        : await api<LabSession>(sessionPath(ownActive!.id), { method: 'DELETE' })
      if (client.getQueryData<User>(currentUserKey)?.id !== user?.id) return
      await client.cancelQueries({ queryKey: activeSessionKey })
      if (client.getQueryData<User>(currentUserKey)?.id !== user?.id) return
      client.setQueryData(activeSessionKey, updated)
      setLastSession(updated)
    },
    onError: (error) => {
      if (error instanceof ApiError && error.status === 409) void activeQuery.refetch()
    },
  })

  if (detail.isPending) return <Busy />
  if (!detail.data) return <RequestError error={detail.error} retry={() => void detail.refetch()} />
  const { lab, durationSeconds, introduction, steps } = detail.data
  const feedback = result.data && results[result.data.status]
  const label = session && (expired && session.status === 'READY' ? 'Phiên đã hết thời hạn' : statusLabels[session.status])

  return <>
    <header className="page-heading detail-heading">
      <Link to="/labs" className="back-link"><ArrowLeftOutlined aria-hidden /> Thư viện bài lab</Link>
      <h1>{lab.title}</h1>
      <Space wrap><DifficultyTag value={lab.difficulty} /><span className="muted"><ClockCircleOutlined /> {Math.ceil(durationSeconds / 60)} phút</span></Space>
    </header>
    <RequestError error={activeQuery.error} retry={() => void activeQuery.refetch()} />
    <RequestError error={finalSession.error} retry={() => void finalSession.refetch()} />
    <RequestError error={action.error} />
    {otherSession && <Alert className="form-feedback" type="info" showIcon title="Bạn đang có một bài lab đang chạy."
      action={<Link to={labPath(otherSession.slug)}>Về phiên đang làm</Link>} />}
    <div className="workspace-grid">
      <section className="surface instructions" aria-labelledby="instructions-title">
        <h2 id="instructions-title">Hướng dẫn</h2>
        {(introduction || lab.description) && <p className="multiline muted">{introduction || lab.description}</p>}
        {steps.length ? <ol className="lab-steps">{steps.map((step, index) => <li key={index}>
          <h3>{step.title}</h3>
          <p className="multiline">{step.instruction}</p>
          {step.hint && <Collapse size="small" items={[{ key: 'hint', label: 'Gợi ý', children: <p className="multiline">{step.hint}</p> }]} />}
        </li>)}</ol> : <p className="muted">Bài lab này chưa có hướng dẫn theo từng bước.</p>}
      </section>
      <section className="workspace-session" aria-labelledby="session-title">
        <div className="surface session-card">
          <h2 id="session-title">Phiên thực hành</h2>
          <div className="session-status" role="status">
            <Tag color={ready ? 'green' : session?.status === 'FAILED' ? 'red' : 'default'}>{label ?? 'Chưa bắt đầu'}</Tag>
            {ready && session?.expiresAt && <span className="muted">Hết hạn lúc {new Date(session.expiresAt).toLocaleTimeString('vi-VN')}</span>}
          </div>
          {session?.failureCode && failureLabels[session.failureCode] && <p>{failureLabels[session.failureCode]}</p>}
          <Space wrap>
            {!ownActive && !otherSession && <Button type="primary" icon={<PlayCircleOutlined aria-hidden />} disabled={!activeQuery.isSuccess ||
              Boolean(session && session.status !== 'TERMINATED')} loading={action.isPending && action.variables === 'start'}
              onClick={() => action.mutate('start')}>Bắt đầu</Button>}
            {ready && <Button type="primary" disabled={action.isPending || result.data?.status === 'PENDING'}
              loading={action.isPending && action.variables === 'submit'} onClick={() => action.mutate('submit')}>Nộp bài</Button>}
            {ownActive && <Button danger disabled={action.isPending || session?.status === 'TERMINATING'}
              onClick={() => modal.confirm({ title: 'Kết thúc lab?', content: 'Môi trường thực hành của phiên này sẽ được dọn dẹp.',
                okText: 'Kết thúc lab', cancelText: 'Hủy', okButtonProps: { danger: true },
                onOk: () => action.mutateAsync('finish') })}>Kết thúc lab</Button>}
          </Space>
          {feedback && <Alert className="session-result" showIcon type={feedback.type} title={feedback.text} />}
          {!(result.error instanceof ApiError && result.error.status === 404) && <RequestError error={result.error} retry={() => void result.refetch()} />}
        </div>
        {ready && ownActive && <TerminalPanel key={`${ownActive.id}:${ownActive.generation}`} sessionId={ownActive.id} node="workstation" autoConnect />}
      </section>
    </div>
  </>
}

export default function LabDetailPage() {
  const { slug = '' } = useParams()
  return <LabWorkspace key={slug} slug={slug} />
}
