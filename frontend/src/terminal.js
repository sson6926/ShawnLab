import { Terminal } from '@xterm/xterm'
import { FitAddon } from '@xterm/addon-fit'
import '@xterm/xterm/css/xterm.css'
import { postWithCsrf, readApiJson } from './api.js'
import { setupAuth } from './auth.js'
import { setupLabWorkspace } from './labs.js'
import './terminal.css'

const display = document.querySelector('#terminal')
const status = document.querySelector('#status')
const form = document.querySelector('#manual-connect')
const panel = document.querySelector('#terminal-panel')
const submit = document.querySelector('#reconnect')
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
let signedIn = false
let connectionVersion = 0
let target
const encoder = new TextEncoder()

new ResizeObserver(() => {
  if (signedIn && !panel.hidden) fit.fit()
}).observe(display)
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

function setTarget(next, autoConnect = false) {
  if (next && target?.session === next.session && target?.node === next.node
      && target?.generation === next.generation) return
  connectionVersion++
  const previous = socket
  socket = undefined
  ready = false
  target = next
  previous?.close(1000)
  panel.hidden = !next
  submit.disabled = false
  disconnect.disabled = true
  status.textContent = ''
  terminal.reset()
  if (next) fit.fit()
  if (autoConnect) void connect()
}

const labs = setupLabWorkspace(setTarget, (message) => auth.requireLogin(message))
const auth = setupAuth((authenticated) => {
  signedIn = authenticated
  setTarget(undefined)
  labs.setAuthenticated(authenticated)
})

form.addEventListener('submit', (event) => {
  event.preventDefault()
  setTarget({ session: form.elements.session.value.trim(), node: form.elements.node.value.trim() })
  void connect()
})
submit.addEventListener('click', connect)

async function connect() {
  if (!signedIn || !target || submit.disabled) return
  submit.disabled = true
  const version = connectionVersion
  status.textContent = 'Đang xin quyền truy cập'

  try {
    const session = encodeURIComponent(target.session)
    const response = await postWithCsrf(`/api/v1/lab-sessions/${session}/terminal-tickets`, {
      node: target.node,
    })
    if (version !== connectionVersion) return
    if (response.status === 401) {
      auth.requireLogin('Phiên đăng nhập đã hết hạn. Đăng nhập lại để mở terminal.')
      return
    }
    if (!response.ok) {
      throw new Error(response.status === 403 ? 'Tài khoản chưa có quyền truy cập Lab Session này.' :
        response.status === 503 ? 'Dịch vụ cấp terminal chưa sẵn sàng. Vui lòng thử lại sau.' :
        `Không cấp được terminal ticket (HTTP ${response.status})`)
    }
    const ticketResponse = await readApiJson(response)
    const { ticket, websocketUrl } = ticketResponse ?? {}
    if (typeof ticket !== 'string' || !ticket || typeof websocketUrl !== 'string' || !websocketUrl) {
      throw new Error('Phản hồi thiếu terminal ticket hoặc URL Gateway.')
    }
    const endpoint = new URL(websocketUrl)
    const loopbackDev = import.meta.env.DEV && location.hostname === '127.0.0.1' &&
      endpoint.protocol === 'ws:' && endpoint.hostname === '127.0.0.1'
    if (endpoint.protocol !== 'wss:' && !loopbackDev) throw new Error('Gateway phải dùng WSS')
    if (version !== connectionVersion) return
    const connection = new WebSocket(endpoint)
    socket = connection
    connection.binaryType = 'arraybuffer'
    disconnect.disabled = false
    let reason = ''

    connection.addEventListener('open', () => {
      if (socket !== connection) return
      fit.fit()
      connection.send(JSON.stringify({ type: 'auth', ticket, cols: terminal.cols, rows: terminal.rows }))
    })
    connection.addEventListener('message', ({ data }) => {
      if (socket !== connection) return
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
    connection.addEventListener('close', (event) => {
      if (socket !== connection) return
      socket = undefined
      ready = false
      submit.disabled = false
      disconnect.disabled = true
      status.textContent = reason || event.reason || 'Đã ngắt kết nối'
    })
  } catch (error) {
    if (version !== connectionVersion) return
    status.textContent = error.message
    submit.disabled = false
  }
}
