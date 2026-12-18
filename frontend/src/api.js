export async function readApiJson(response) {
  const contentType = (response.headers.get('Content-Type') || '').split(';')[0].trim().toLowerCase()
  if (contentType !== 'application/json' && !contentType.endsWith('+json')) {
    throw new Error('API trả về dữ liệu khác JSON. Kiểm tra cấu hình định tuyến /api đến Business Backend.')
  }
  try {
    return await response.json()
  } catch {
    throw new Error('Business Backend trả về JSON không hợp lệ.')
  }
}

export async function postWithCsrf(path, data) {
  return sendWithCsrf('POST', path, data)
}

export async function sendWithCsrf(method, path, data) {
  const csrfResponse = await fetch('/api/v1/auth/csrf', { headers: { Accept: 'application/json' } })
  if (csrfResponse.status >= 500) {
    throw new Error(`Business Backend không khả dụng (HTTP ${csrfResponse.status}).`)
  }
  if (!csrfResponse.ok) throw new Error(`Không lấy được CSRF token (HTTP ${csrfResponse.status}).`)
  const csrf = await readApiJson(csrfResponse)
  if (typeof csrf?.headerName !== 'string' || !csrf.headerName || typeof csrf.token !== 'string' || !csrf.token) {
    throw new Error('Phản hồi CSRF thiếu tên header hoặc token.')
  }
  const headers = { Accept: 'application/json', [csrf.headerName]: csrf.token }
  if (data !== undefined) headers['Content-Type'] = 'application/json'
  return fetch(path, {
    method,
    headers,
    body: data === undefined ? undefined : JSON.stringify(data),
  })
}
