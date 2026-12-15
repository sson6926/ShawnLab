import { Terminal } from '@xterm/xterm'
import { FitAddon } from '@xterm/addon-fit'
import '@xterm/xterm/css/xterm.css'
import './terminal.css'

const display = document.querySelector('#terminal')
const status = document.querySelector('#status')
const form = document.querySelector('#connect')
const submit = form.querySelector('button[type=submit]')
const disconnect = document.querySelector('#disconnect')
const terminal = new Terminal({
  cursorBlink: true,
  fontSize: 14,
  theme: { background: '#111b26', foreground: '#dce7ee', cursor: '#72e0bf' },
})
const fit = new FitAddon()
terminal.loadAddon(fit)
terminal.open(display)
let socket
let ready = false
const encoder = new TextEncoder()

new ResizeObserver(() => fit.fit()).observe(display)
terminal.onResize(({ cols, rows }) => {
  if (ready) socket.send(JSON.stringify({ type: 'resize', cols, rows }))
})

terminal.onData((data) => {
  if (!ready) return
  const input = encoder.encode(data)
  if (socket.bufferedAmount + input.length > 128 * 1024) {
    socket.close(1000)
    return
  }
  for (let offset = 0; offset < input.length; offset += 4096) {
    socket.send(input.subarray(offset, offset + 4096))
  }
})

disconnect.addEventListener('click', () => socket?.close(1000))
window.addEventListener('pagehide', () => socket?.close(1000))
form.elements.session.value = new URLSearchParams(location.search).get('session') ?? ''

form.addEventListener('submit', async (event) => {
  event.preventDefault()
  if (submit.disabled) return
  submit.disabled = true
  status.textContent = 'Đang xin quyền truy cập'

  try {
    const csrfResponse = await fetch('/api/v1/auth/csrf')
    if (!csrfResponse.ok) throw new Error('Không lấy được CSRF token')
    const csrf = await csrfResponse.json()
    const session = encodeURIComponent(form.elements.session.value.trim())
    const response = await fetch(`/api/v1/lab-sessions/${session}/terminal-tickets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
      body: JSON.stringify({ node: form.elements.node.value.trim() }),
    })
    if (!response.ok) {
      throw new Error(response.status === 401 ? 'Đăng nhập ShawnLab trước khi mở terminal' :
        `Không cấp được terminal ticket (HTTP ${response.status})`)
    }
    const { ticket, websocketUrl } = await response.json()
    const endpoint = new URL(websocketUrl)
    if (endpoint.protocol !== 'wss:') throw new Error('Gateway phải dùng WSS')
    socket = new WebSocket(endpoint)
    socket.binaryType = 'arraybuffer'
    disconnect.disabled = false
    let reason = ''

    socket.addEventListener('open', () => {
      fit.fit()
      socket.send(JSON.stringify({ type: 'auth', ticket, cols: terminal.cols, rows: terminal.rows }))
    })
    socket.addEventListener('message', ({ data }) => {
      if (typeof data !== 'string') {
        if (ready) terminal.write(new Uint8Array(data))
        return
      }
      const message = JSON.parse(data)
      if (message.type === 'connected') {
        ready = true
        terminal.reset()
        terminal.focus()
        status.textContent = `Đã kết nối với ${message.node}`
      } else if (message.type === 'closed') {
        reason = message.reason
      }
    })
    socket.addEventListener('close', (event) => {
      ready = false
      submit.disabled = false
      disconnect.disabled = true
      status.textContent = reason || event.reason || 'Đã ngắt kết nối'
    })
  } catch (error) {
    status.textContent = error.message
    submit.disabled = false
  }
})
