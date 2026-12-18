import { CodeOutlined, DisconnectOutlined, ReloadOutlined } from '@ant-design/icons'
import { Button } from 'antd'
import { FitAddon } from '@xterm/addon-fit'
import { Terminal } from '@xterm/xterm'
import { useEffect, useRef, useState } from 'react'
import { api, ApiError, errorMessage } from '../../shared/api/client'
import { sessionPath } from '../labs/api'
import '@xterm/xterm/css/xterm.css'

type Connection = { state: 'idle' | 'connecting' | 'ready' | 'error'; text: string }
type TerminalEvent = { type: 'connected'; node: string } | { type: 'closed'; reason: string }
type Ticket = { ticket: string; websocketUrl: string }

const closeMessages: Record<string, string> = {
  ACCESS_REVOKED: 'Quyền truy cập đã bị thu hồi.',
  CONNECTION_LIMIT_EXCEEDED: 'Gateway đã đạt giới hạn kết nối. Vui lòng thử lại sau.',
  ENVIRONMENT_EXPIRED: 'Phiên lab đã hết thời hạn.',
  ENVIRONMENT_RESET: 'Môi trường đã được khởi tạo lại.',
  ENVIRONMENT_TERMINATED: 'Môi trường lab đã kết thúc.',
  IDLE_TIMEOUT: 'Đã ngắt kết nối do không hoạt động.',
  INVALID_TICKET: 'Gateway đã từ chối thông tin xác thực. Hãy kết nối lại để lấy ticket mới.',
  PROCESS_EXITED: 'Tiến trình shell đã kết thúc.',
  SERVER_SHUTDOWN: 'Gateway đã ngắt kết nối. Bạn có thể thử lại.',
  TARGET_UNAVAILABLE: 'Node chưa sẵn sàng.',
  TRANSPORT_ERROR: 'Không kết nối được với Gateway. Hãy thử lại.',
}

const idle: Connection = { state: 'idle', text: 'Chưa kết nối' }

export default function TerminalPanel({ sessionId, node, autoConnect = false }: {
  sessionId: string; node: string; autoConnect?: boolean
}) {
  const display = useRef<HTMLDivElement>(null)
  const controls = useRef<{ connect: () => void; disconnect: () => void } | null>(null)
  const [connection, setConnection] = useState<Connection>(idle)

  useEffect(() => {
    if (!display.current) return
    const element = display.current
    const terminal = new Terminal({
      cursorBlink: true, fontSize: 14, scrollback: 2000,
      theme: { background: '#101b22', foreground: '#e2edea', cursor: '#75e4bf' },
    })
    const fit = new FitAddon()
    terminal.loadAddon(fit)
    terminal.open(element)
    terminal.textarea?.setAttribute('aria-label', 'Phiên terminal')

    function fitTerminal() {
      const dimensions = fit.proposeDimensions()
      if (!dimensions) return
      if (dimensions.cols > 500 || dimensions.rows > 300) {
        terminal.resize(Math.min(dimensions.cols, 500), Math.min(dimensions.rows, 300))
      } else {
        fit.fit()
      }
    }

    const observer = new ResizeObserver(fitTerminal)
    observer.observe(element)
    const encoder = new TextEncoder()
    let request: AbortController | undefined
    let socket: WebSocket | undefined
    let timeout: number | undefined
    let ready = false
    let disposed = false

    function disconnect(next: Connection = idle) {
      request?.abort()
      request = undefined
      window.clearTimeout(timeout)
      const previous = socket
      socket = undefined
      ready = false
      previous?.close(1000)
      if (!disposed) setConnection(next)
    }

    const resize = terminal.onResize(({ cols, rows }) => {
      if (ready && socket?.readyState === WebSocket.OPEN) socket.send(JSON.stringify({ type: 'resize', cols, rows }))
    })
    const input = terminal.onData((value) => {
      if (!ready || socket?.readyState !== WebSocket.OPEN) return
      const data = encoder.encode(value)
      if (socket.bufferedAmount + data.length > 128 * 1024) {
        disconnect({ state: 'error', text: 'Đường truyền quá tải. Hãy kết nối lại.' })
        return
      }
      for (let offset = 0; offset < data.length; offset += 4096) socket.send(data.subarray(offset, offset + 4096))
    })

    async function connect() {
      if (request || socket || disposed) return
      const controller = new AbortController()
      request = controller
      terminal.reset()
      setConnection({ state: 'connecting', text: 'Đang kết nối…' })
      timeout = window.setTimeout(() => disconnect({ state: 'error', text: 'Kết nối quá thời gian chờ. Hãy thử lại.' }), 15000)
      try {
        const { ticket, websocketUrl } = await api<Ticket>(`${sessionPath(sessionId)}/terminal-tickets`, {
          method: 'POST', body: { node }, signal: controller.signal,
        })
        if (controller.signal.aborted) return
        if (!ticket || !websocketUrl) throw new Error('Phản hồi thiếu thông tin kết nối terminal.')
        const endpoint = new URL(websocketUrl)
        const loopback = import.meta.env.DEV && location.hostname === '127.0.0.1' &&
          endpoint.protocol === 'ws:' && endpoint.hostname === '127.0.0.1'
        if ((endpoint.protocol !== 'wss:' && !loopback) || endpoint.username || endpoint.password) {
          throw new Error('Địa chỉ Gateway không hợp lệ. Bản triển khai yêu cầu WSS.')
        }
        const current = new WebSocket(endpoint)
        socket = current
        current.binaryType = 'arraybuffer'
        let reason: string | undefined

        current.addEventListener('open', () => {
          if (socket !== current) return
          fitTerminal()
          current.send(JSON.stringify({ type: 'auth', ticket, cols: terminal.cols, rows: terminal.rows }))
        })
        current.addEventListener('message', ({ data }) => {
          if (socket !== current) return
          if (data instanceof ArrayBuffer) {
            if (ready) terminal.write(new Uint8Array(data))
            return
          }
          if (typeof data !== 'string') return
          try {
            const message: TerminalEvent = JSON.parse(data)
            if (message?.type === 'connected') {
              ready = true
              window.clearTimeout(timeout)
              setConnection({ state: 'ready', text: `Đã kết nối với ${message.node}` })
              terminal.focus()
            } else if (message?.type === 'closed') {
              reason = message.reason
            }
          } catch {
            disconnect({ state: 'error', text: 'Gateway trả về dữ liệu không hợp lệ.' })
          }
        })
        current.addEventListener('error', () => {
          if (socket === current) reason = 'TRANSPORT_ERROR'
        })
        current.addEventListener('close', () => {
          if (socket !== current) return
          socket = undefined
          ready = false
          window.clearTimeout(timeout)
          setConnection({ state: 'error', text: (reason && closeMessages[reason]) || 'Đã ngắt kết nối. Bạn có thể thử lại.' })
        })
      } catch (error) {
        if (controller.signal.aborted) return
        const text = error instanceof ApiError && error.status === 409
          ? 'Môi trường của phiên này chưa sẵn sàng.' : errorMessage(error)
        disconnect({ state: 'error', text })
      } finally {
        if (request === controller) request = undefined
      }
    }

    const onPageHide = () => disconnect()
    window.addEventListener('pagehide', onPageHide)
    controls.current = { connect: () => void connect(), disconnect: () => disconnect() }
    setConnection(idle)
    if (autoConnect) void connect()

    return () => {
      disposed = true
      controls.current = null
      window.removeEventListener('pagehide', onPageHide)
      disconnect()
      observer.disconnect()
      input.dispose()
      resize.dispose()
      terminal.dispose()
    }
  }, [sessionId, node, autoConnect])

  const connected = connection.state === 'ready' || connection.state === 'connecting'
  return <section className="terminal-panel" aria-label="Terminal">
    <header className="terminal-header">
      <div className="terminal-title"><CodeOutlined /> Terminal <span>{node}</span></div>
      {connected
        ? <Button size="small" icon={<DisconnectOutlined />} onClick={() => controls.current?.disconnect()}>Ngắt kết nối</Button>
        : <Button size="small" icon={<ReloadOutlined />} onClick={() => controls.current?.connect()}>Kết nối lại</Button>}
    </header>
    <div className="terminal-screen" ref={display} />
    <div className="terminal-status" data-state={connection.state} role="status">{connection.text}</div>
  </section>
}
