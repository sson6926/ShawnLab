import { readApiJson, sendWithCsrf } from './api.js'

const sessionPath = (id) => `/api/v1/lab-sessions/${encodeURIComponent(id)}`
const labPath = (slug) => `/api/v1/labs/${encodeURIComponent(slug)}`
const sessionLabels = {
  REQUESTED: 'Đang chờ cấp môi trường…',
  PROVISIONING: 'Đang khởi tạo môi trường…',
  READY: 'Môi trường đã sẵn sàng.',
  RESETTING: 'Đang khởi tạo lại môi trường…',
  FAILED: 'Không cấp được môi trường. Kết thúc lab để dọn tài nguyên trước khi thử lại.',
  TERMINATING: 'Đang dọn môi trường…',
  TERMINATED: 'Đã kết thúc lab.',
}
const resultLabels = {
  PENDING: 'Đang chấm bài…',
  PASSED: 'Đạt',
  FAILED: 'Chưa đạt. Kiểm tra lại đường dẫn và nội dung tệp rồi nộp lại.',
  ERROR: 'Lỗi khi chấm. Bạn có thể nộp lại khi môi trường sẵn sàng.',
}
const lifecycleReasons = {
  CAPACITY_TIMEOUT: 'Đã hết thời gian chờ tài nguyên.',
  PROVISION_TIMEOUT: 'Môi trường không khởi tạo kịp.',
  TARGET_UNAVAILABLE: 'Pod của phiên không còn sẵn sàng.',
  RESET_TIMEOUT: 'Môi trường không khởi tạo lại kịp.',
  ENVIRONMENT_EXPIRED: 'Phiên lab đã hết thời lượng.',
}

export function setupLabWorkspace(setTerminal, requireLogin) {
  const list = document.querySelector('#lab-list')
  const detail = document.querySelector('#lab-detail')
  const title = document.querySelector('#lab-title')
  const introduction = document.querySelector('#lab-introduction')
  const steps = document.querySelector('#lab-steps')
  const start = document.querySelector('#start-lab')
  const finish = document.querySelector('#finish-lab')
  const submit = document.querySelector('#submit-lab')
  const status = document.querySelector('#lab-status')
  const result = document.querySelector('#lab-result')
  const error = document.querySelector('#lab-error')
  const manual = document.querySelector('#manual-terminal')
  let epoch = 0
  let signedIn = false
  let selected
  let session
  let submission
  let busy = false
  let timer

  async function request(path, method) {
    const version = epoch
    const response = method ? await sendWithCsrf(method, path) :
      await fetch(path, { headers: { Accept: 'application/json' }, cache: 'no-store' })
    if (response.status === 401) {
      if (version === epoch) requireLogin('Phiên đăng nhập đã hết hạn. Đăng nhập lại để tiếp tục.')
      throw new Error('Phiên đăng nhập đã hết hạn.')
    }
    if (response.status === 204) return null
    const body = await readApiJson(response)
    if (!response.ok) throw new Error(body.detail || `Yêu cầu chưa thực hiện được (HTTP ${response.status}).`)
    return body
  }

  function render() {
    const active = session && session.status !== 'TERMINATED'
    const ready = active && session.status === 'READY' && Date.parse(session.expiresAt) > Date.now()
    start.hidden = Boolean(active)
    start.disabled = busy
    finish.hidden = !active
    finish.disabled = busy || session?.status === 'TERMINATING'
    submit.hidden = !ready
    submit.disabled = busy || submission?.status === 'PENDING'
    manual.hidden = Boolean(active)
    for (const button of list.querySelectorAll('button')) button.disabled = busy || Boolean(active)
    status.textContent = session ? (sessionLabels[session.status] || session.status) : ''
    const reason = lifecycleReasons[session?.failureCode]
    if (reason) status.textContent += ` ${reason}`
    if (ready) status.textContent += ` Hết hạn lúc ${new Date(session.expiresAt).toLocaleTimeString()}.`
    result.textContent = submission ? resultLabels[submission.status] : ''
    if (ready) {
      setTerminal({ session: session.id, node: 'workstation', generation: session.generation }, true)
    } else if (session) {
      setTerminal(undefined)
    }
  }

  async function select(slug, version) {
    const content = await request(labPath(slug))
    if (version !== epoch) return
    selected = content.lab.slug
    title.textContent = content.lab.title
    introduction.textContent = [content.introduction || content.lab.description,
      `Thời lượng ${Math.ceil(content.durationSeconds / 60)} phút.`].filter(Boolean).join('\n')
    steps.replaceChildren(...content.steps.map((step) => {
      const item = document.createElement('li')
      const heading = document.createElement('strong')
      heading.textContent = step.title
      item.append(heading, document.createTextNode(`\n${step.instruction}`))
      if (step.hint) {
        const details = document.createElement('details')
        const summary = document.createElement('summary')
        summary.textContent = 'Gợi ý'
        details.append(summary, document.createTextNode(step.hint))
        item.append(details)
      }
      return item
    }))
    detail.hidden = false
  }

  function run(task) {
    if (!signedIn || busy) return
    const version = epoch
    busy = true
    error.textContent = ''
    clearTimeout(timer)
    render()
    void task(version).catch((failure) => {
      if (version === epoch) error.textContent = failure.message
    }).finally(() => {
      if (version !== epoch) return
      busy = false
      render()
      schedule()
    })
  }

  function schedule() {
    if (!signedIn || !session || (session.status === 'TERMINATED' && submission?.status !== 'PENDING')) return
    timer = setTimeout(() => run(async (version) => {
      const current = await request(sessionPath(session.id))
      if (version !== epoch) return
      session = current
      if (submission?.status === 'PENDING') {
        const updated = await request(`${sessionPath(session.id)}/submissions/${submission.id}`)
        if (version === epoch) submission = updated
      }
    }), session.status === 'READY' && submission?.status !== 'PENDING' ? 4000 : 1800)
  }

  start.addEventListener('click', () => run(async (version) => {
    const started = await request(`${labPath(selected)}/sessions`, 'POST')
    if (version !== epoch) return
    session = started
    submission = undefined
  }))
  finish.addEventListener('click', () => run(async (version) => {
    const ended = await request(sessionPath(session.id), 'DELETE')
    if (version === epoch) session = ended
  }))
  submit.addEventListener('click', () => run(async (version) => {
    const graded = await request(`${sessionPath(session.id)}/submissions`, 'POST')
    if (version !== epoch) return
    submission = graded
    sessionStorage.setItem(`shawnlab-submission-${session.id}`, graded.id)
  }))

  return {
    setAuthenticated(authenticated) {
      epoch++
      signedIn = authenticated
      clearTimeout(timer)
      busy = false
      selected = session = submission = undefined
      detail.hidden = true
      list.replaceChildren()
      error.textContent = ''
      render()
      run(async (version) => {
        const [catalog, active] = await Promise.all([request('/api/v1/labs'), request('/api/v1/lab-sessions/active')])
        if (version !== epoch) return
        const buttons = catalog.map((lab) => {
          const button = document.createElement('button')
          button.textContent = lab.title
          button.addEventListener('click', () => run(async (selectionVersion) => {
            session = submission = undefined
            await select(lab.slug, selectionVersion)
          }))
          return button
        })
        list.replaceChildren(...(buttons.length ? buttons : [document.createTextNode('Chưa có bài lab đã xuất bản.')]))
        if (active) {
          await select(active.slug, version)
          if (version !== epoch) return
          session = active
          const submissionId = sessionStorage.getItem(`shawnlab-submission-${session.id}`)
          if (submissionId) {
            const restored = await request(`${sessionPath(session.id)}/submissions/${encodeURIComponent(submissionId)}`)
            if (version === epoch) submission = restored
          }
        } else if (catalog.length === 1) {
          await select(catalog[0].slug, version)
        }
      })
    },
  }
}
