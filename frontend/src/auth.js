import { postWithCsrf, readApiJson } from './api.js'

export function setupAuth(onChange) {
  const signIn = document.querySelector('#sign-in')
  const workspace = document.querySelector('#workspace')
  const status = document.querySelector('#auth-status')
  const title = document.querySelector('#auth-title')
  const form = document.querySelector('#auth-form')
  const submit = document.querySelector('#auth-submit')
  const toggle = document.querySelector('#auth-switch')
  const identity = document.querySelector('#identity')
  const signOut = document.querySelector('#sign-out')
  let registering = false

  function setMode(next) {
    registering = next
    title.textContent = submit.textContent = next ? 'Tạo tài khoản' : 'Đăng nhập'
    toggle.textContent = next ? 'Quay lại đăng nhập' : 'Tạo tài khoản'
    for (const label of form.querySelectorAll('[data-registration]')) {
      label.hidden = !next
      label.querySelector('input').disabled = !next
    }
    form.elements.username.pattern = next ? '[A-Za-z0-9_.\\-]{1,50}' : ''
    if (!next) form.elements.username.removeAttribute('pattern')
    form.elements.password.autocomplete = next ? 'new-password' : 'current-password'
    form.elements.password.minLength = next ? 8 : 0
  }

  function setUser(user, message = '') {
    signIn.hidden = Boolean(user)
    workspace.hidden = !user
    identity.textContent = user?.displayName || user?.username || ''
    status.textContent = message
    onChange(Boolean(user))
  }

  function requireLogin(message) {
    setMode(false)
    setUser(null, message)
    form.elements.username.focus()
  }

  toggle.addEventListener('click', () => {
    setMode(!registering)
    form.elements.password.value = ''
    form.elements.username.focus()
    status.textContent = ''
  })

  form.addEventListener('submit', async (event) => {
    event.preventDefault()
    if (submit.disabled) return
    submit.disabled = toggle.disabled = true
    status.textContent = ''
    const credentials = {
      username: form.elements.username.value.trim(),
      password: form.elements.password.value,
    }
    try {
      if (registering) {
        const result = await postWithCsrf('/api/v1/auth/register', {
          ...credentials,
          displayName: form.elements.displayName.value.trim(),
          email: form.elements.email.value.trim(),
        })
        if (!result.ok) {
          throw new Error(result.status === 409 ? 'Tên đăng nhập hoặc email đã được sử dụng.' :
            `Không tạo được tài khoản (HTTP ${result.status}).`)
        }
        setMode(false)
      }
      const result = await postWithCsrf('/api/v1/auth/login', credentials)
      if (!result.ok) {
        throw new Error(result.status === 401 ? 'Tên đăng nhập hoặc mật khẩu không đúng.' :
          result.status === 403 ? 'Tài khoản không truy cập được hoặc phiên biểu mẫu đã hết hạn.' :
            `Không đăng nhập được (HTTP ${result.status}).`)
      }
      const user = await readApiJson(result)
      if (!user?.id) throw new Error('Phản hồi đăng nhập thiếu thông tin người dùng.')
      form.reset()
      setUser(user)
    } catch (error) {
      status.textContent = error.message
    } finally {
      form.elements.password.value = ''
      submit.disabled = toggle.disabled = false
    }
  })

  signOut.addEventListener('click', async () => {
    signOut.disabled = true
    try {
      const result = await postWithCsrf('/api/v1/auth/logout')
      if (!result.ok) throw new Error(`Không đăng xuất được (HTTP ${result.status}).`)
      requireLogin('Đã đăng xuất.')
    } catch (error) {
      status.textContent = error.message
    } finally {
      signOut.disabled = false
    }
  })

  async function restore() {
    try {
      const result = await fetch('/api/v1/users/me', { headers: { Accept: 'application/json' } })
      if (result.status === 401) {
        setUser(null)
        return
      }
      if (!result.ok) throw new Error(`Không kiểm tra được phiên đăng nhập (HTTP ${result.status}).`)
      const user = await readApiJson(result)
      if (!user?.id) throw new Error('Phản hồi hồ sơ thiếu thông tin người dùng.')
      setUser(user)
    } catch (error) {
      setUser(null, error.message)
    }
  }

  void restore()
  return { requireLogin }
}
