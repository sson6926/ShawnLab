import { expect, test, type Page } from '@playwright/test'

const learner = {
  id: '460fa829-e249-4728-9811-aff089749ac2', username: 'learner', email: 'learner@example.com',
  displayName: 'Người học', roles: ['USER'], status: 'ACTIVE', createdAt: '2026-01-01T00:00:00Z',
}
const lab = { slug: 'terminal', title: 'Làm quen với terminal', difficulty: 'BEGINNER', description: 'Bài thực hành mẫu' }
const detail = { lab, durationSeconds: 600, steps: [{ title: 'Tạo tệp', instruction: 'Lưu câu trả lời.', hint: 'Dùng terminal.' }] }

async function mockApi(page: Page, options: { signedIn?: boolean; admin?: boolean } = {}) {
  let user = { ...learner, roles: options.admin ? ['USER', 'ADMIN'] : learner.roles }
  let signedIn = Boolean(options.signedIn)
  let status = ''
  let result = ''
  let registered = false
  const expiresAt = new Date(Date.now() + 600000).toISOString()
  const session = () => ({ id: 'sample-session', slug: lab.slug, status, generation: status === 'REQUESTED' ? 0 : 1, expiresAt })
  const submission = () => ({ id: 'attempt-1', status: result, generation: 1, createdAt: new Date().toISOString() })

  await page.route('**/api/v1/**', async (route) => {
    const request = route.request()
    const url = new URL(request.url())
    const path = url.pathname.replace('/api/v1', '')
    const method = request.method()
    const json = (data: unknown, code = 200) => route.fulfill({ status: code, json: data })
    const empty = () => route.fulfill({ status: 204 })
    if (path === '/auth/csrf') return json({ headerName: 'X-CSRF-TOKEN', token: 'test-csrf' })
    if (method !== 'GET') expect(request.headers()['x-csrf-token']).toBe('test-csrf')
    if (path === '/auth/register') {
      registered = true
      const { username, displayName, email } = request.postDataJSON()
      user = { ...user, username, displayName, email, roles: learner.roles }
      return json(user, 201)
    }
    if (path === '/auth/login') {
      if (request.postDataJSON().password === 'incorrect') return json({ code: 'INVALID_CREDENTIALS' }, 401)
      signedIn = true
      return json(user)
    }
    if (!signedIn) return json({ code: 'AUTHENTICATION_REQUIRED' }, 401)
    if (path === '/auth/logout' || path === '/users/me/password') {
      signedIn = false
      return empty()
    }
    if (path === '/users/me') {
      if (method === 'PATCH') user = { ...user, ...request.postDataJSON() }
      return json(user)
    }
    if (path === '/labs') return json([lab])
    if (path === '/labs/terminal') return json(detail)
    if (path === '/lab-sessions/active') {
      if (status === 'REQUESTED') status = 'READY'
      if (status === 'TERMINATING') status = 'TERMINATED'
      return status && status !== 'TERMINATED' ? json(session()) : empty()
    }
    if (path === '/labs/terminal/sessions') {
      status = 'REQUESTED'
      return json(session(), 202)
    }
    if (path === '/lab-sessions/sample-session') {
      if (method === 'DELETE') status = 'TERMINATING'
      return json(session(), method === 'DELETE' ? 202 : 200)
    }
    if (path === '/lab-sessions/sample-session/terminal-tickets') {
      expect(request.postDataJSON()).toEqual({ node: 'workstation' })
      return json({ ticket: 'test-ticket', websocketUrl: 'wss://127.0.0.1:5179/ws/v1/terminal' })
    }
    if (path === '/lab-sessions/sample-session/submissions') {
      result = 'PENDING'
      return json(submission(), 202)
    }
    if (path === '/lab-sessions/sample-session/submissions/attempt-1') return json(submission())
    if (path.startsWith('/admin/') && !user.roles.includes('ADMIN')) return json({ code: 'ACCESS_DENIED' }, 403)
    if (path === '/admin/users') return json({
      content: [learner], page: Number(url.searchParams.get('page')), size: 20, totalElements: 24, totalPages: 2,
    })
    if (path === `/admin/users/${learner.id}`) return json(learner)
    if (path === `/admin/users/${learner.id}/status`) return json({ ...learner, status: request.postDataJSON().status })
    if (path === '/admin/labs') {
      if (request.postDataJSON().slug === 'trung') return json({ code: 'LAB_SLUG_EXISTS' }, 409)
      return json({ labId: 'lab-001', versionId: 'version-001' }, 201)
    }
    if (path === '/admin/lab-sessions/sample-session/terminal-access') return empty()
    return json({ detail: `Unmocked route ${method} ${path}` }, 404)
  })

  return { expire: () => { signedIn = false }, pass: () => { result = 'PASSED' }, registered: () => registered }
}

test('preserves the requested route through login and shows invalid credentials', async ({ page }) => {
  await mockApi(page)
  await page.goto('/labs/terminal')
  await expect(page).toHaveURL(/\/login$/)
  await page.getByLabel('Tên đăng nhập').fill('learner')
  await page.getByLabel('Mật khẩu', { exact: true }).fill('incorrect')
  await page.getByRole('button', { name: 'Đăng nhập' }).click()
  await expect(page.getByText('Tên đăng nhập hoặc mật khẩu không đúng.')).toBeVisible()
  await page.getByLabel('Mật khẩu', { exact: true }).fill('valid-password')
  await page.getByRole('button', { name: 'Đăng nhập' }).click()
  await expect(page).toHaveURL(/\/labs\/terminal$/)
  await expect(page.getByRole('heading', { name: lab.title })).toBeVisible()
})

test('creates an account and signs in', async ({ page }) => {
  const backend = await mockApi(page)
  await page.goto('/register')
  await page.getByLabel('Tên đăng nhập').fill('new.learner')
  await page.getByLabel('Tên hiển thị').fill('Học viên mới')
  await page.getByLabel('Email', { exact: true }).fill('new@example.com')
  await page.getByLabel('Mật khẩu', { exact: true }).fill('valid-password')
  await page.getByRole('button', { name: 'Tạo tài khoản' }).click()
  await expect(page.getByRole('heading', { name: 'Thư viện bài lab' })).toBeVisible()
  expect(backend.registered()).toBe(true)
})

test('restores the terminal and pending submission after reload and ends the lab', async ({ page }) => {
  const backend = await mockApi(page, { signedIn: true })
  await page.routeWebSocket('**/ws/v1/terminal', (ws) => ws.onMessage((data) => {
    if (typeof data !== 'string') return
    const message = JSON.parse(data)
    if (message.type === 'auth') {
      expect(message.ticket).toBe('test-ticket')
      ws.send(JSON.stringify({ type: 'connected', node: 'workstation' }))
    }
  }))
  await page.goto('/labs/terminal')
  await page.getByRole('button', { name: 'Bắt đầu' }).click()
  await expect(page.getByText('Đã kết nối với workstation')).toBeVisible()
  await page.getByRole('button', { name: 'Nộp bài' }).click()
  await expect(page.getByText('Đang chấm bài…')).toBeVisible()
  await page.reload()
  await expect(page.getByText('Đã kết nối với workstation')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Nộp bài' })).toBeDisabled()
  backend.pass()
  await expect(page.getByText('Đạt', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: 'Kết thúc lab' }).click()
  await page.getByRole('dialog').getByRole('button', { name: 'Kết thúc lab' }).click()
  await expect(page.getByText('Đã kết thúc lab')).toBeVisible()
  await expect(page.getByRole('region', { name: 'Terminal' })).toHaveCount(0)
  await expect(page.getByRole('button', { name: 'Bắt đầu' })).toBeEnabled()
})

test('blocks learner admin routes and relays session expiry', async ({ page }) => {
  const backend = await mockApi(page, { signedIn: true })
  await page.goto('/admin/users')
  await expect(page.getByText('Bạn không có quyền quản trị')).toBeVisible()
  backend.expire()
  await page.getByRole('link', { name: 'Về thư viện bài lab' }).click()
  await expect(page).toHaveURL(/\/login$/)
  await expect(page.getByText('Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.')).toBeVisible()
})

test('uses server-side admin pagination and edits the user status', async ({ page }) => {
  await mockApi(page, { signedIn: true, admin: true })
  await page.goto('/admin/users')
  const request = page.waitForRequest((value) => value.url().includes('/admin/users?page=1&size=20'))
  await page.getByTitle('2', { exact: true }).click()
  await request
  await page.getByRole('link', { name: 'Xem chi tiết' }).click()
  await page.getByRole('combobox', { name: 'Trạng thái tài khoản' }).click()
  await page.getByText('Tạm khóa', { exact: true }).click()
  await page.getByRole('button', { name: 'Lưu trạng thái' }).click()
  await page.getByRole('dialog').getByRole('button', { name: 'Đồng ý' }).click()
  await expect(page.getByText('Đã cập nhật người dùng.')).toBeVisible()
  await page.getByRole('link', { name: 'Người dùng', exact: true }).last().click()
  await expect(page).toHaveURL(/page=2&size=20/)
})

test('shows a duplicate draft error and the IDs of a created draft', async ({ page }) => {
  await mockApi(page, { signedIn: true, admin: true })
  await page.goto('/admin/labs/new')
  await page.getByLabel('Tiêu đề').fill('Bài nháp')
  await page.getByLabel('Đường dẫn (slug)').fill('trung')
  await page.getByRole('combobox', { name: 'Độ khó' }).click()
  await page.getByText('Cơ bản', { exact: true }).click()
  await page.getByRole('button', { name: 'Tạo bản nháp' }).click()
  await expect(page.getByText('Đường dẫn bài lab đã được sử dụng.')).toBeVisible()
  await page.getByLabel('Đường dẫn (slug)').fill('bai-nhap-moi')
  await page.getByRole('button', { name: 'Tạo bản nháp' }).click()
  await expect(page.getByText('version-001')).toBeVisible()
})

test('updates the profile and returns to login after a password change', async ({ page }) => {
  await mockApi(page, { signedIn: true })
  await page.goto('/profile')
  await page.getByLabel('Tên hiển thị').fill('Tên mới')
  await page.getByLabel('URL ảnh đại diện').fill('https://example.com/avatar.png')
  const profileRequest = page.waitForRequest((request) => request.url().endsWith('/users/me') && request.method() === 'PATCH')
  await page.getByRole('button', { name: 'Lưu hồ sơ' }).click()
  expect((await profileRequest).postDataJSON()).toEqual({ displayName: 'Tên mới', avatarUrl: 'https://example.com/avatar.png' })
  await expect(page.getByText('Đã cập nhật hồ sơ.')).toBeVisible()
  await page.getByLabel('Mật khẩu hiện tại').fill('old-password')
  await page.getByLabel('Mật khẩu mới', { exact: true }).fill('new-password')
  await page.getByLabel('Nhập lại mật khẩu mới').fill('new-password')
  await page.getByRole('button', { name: 'Đổi mật khẩu' }).click()
  await expect(page).toHaveURL(/\/login$/)
  await expect(page.getByText('Đã đổi mật khẩu. Vui lòng đăng nhập lại.')).toBeVisible()
})

test('binds and revokes terminal access with the admin API', async ({ page }) => {
  await mockApi(page, { signedIn: true, admin: true })
  await page.goto('/admin/terminal-access')
  await page.getByLabel('Mã phiên', { exact: true }).fill('sample-session')
  await page.getByLabel('Mã môi trường').fill('sample-environment')
  await page.getByLabel('ID người dùng').fill(learner.id)
  const binding = page.waitForRequest((request) => request.url().endsWith('/sample-session/terminal-access') && request.method() === 'PUT')
  await page.getByRole('button', { name: 'Cấp quyền terminal' }).click()
  expect((await binding).postDataJSON()).toEqual({ environmentId: 'sample-environment', userId: learner.id })
  await expect(page.getByText('Đã cấp quyền terminal.')).toBeVisible()
  await page.getByLabel('Mã phiên cần thu hồi').fill('sample-session')
  await page.getByRole('button', { name: 'Thu hồi quyền terminal' }).click()
  const revoke = page.waitForRequest((request) => request.url().endsWith('/sample-session/terminal-access') && request.method() === 'DELETE')
  await page.getByRole('dialog').getByRole('button', { name: 'Thu hồi', exact: true }).click()
  await revoke
  await expect(page.getByText('Đã thu hồi quyền terminal.')).toBeVisible()
})

test('keeps the legacy terminal link usable on mobile', async ({ page }) => {
  await mockApi(page, { signedIn: true })
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/?session=sample-session')
  await expect(page).toHaveURL(/\/terminal\?session=sample-session$/)
  await expect(page.getByLabel('Mã phiên', { exact: true })).toHaveValue('sample-session')
  await page.getByRole('button', { name: 'Mở điều hướng' }).click()
  await page.getByRole('navigation').filter({ visible: true }).getByRole('link', { name: 'Thư viện bài lab' }).click()
  await expect(page.getByRole('heading', { name: 'Thư viện bài lab' })).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(390)
})
