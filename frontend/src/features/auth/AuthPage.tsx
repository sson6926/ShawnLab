import { ArrowRightOutlined, ExperimentOutlined } from '@ant-design/icons'
import { Alert, Button, Form, Input } from 'antd'
import { useState } from 'react'
import { Link, Navigate, useLocation, useNavigate } from 'react-router-dom'
import { Busy, RequestError } from '../../shared/ui/Feedback'
import { login, register, type Registration } from './api'
import { useSession } from './session'

export default function AuthPage({ registering = false }: { registering?: boolean }) {
  const session = useSession()
  const location = useLocation()
  const navigate = useNavigate()
  const [form] = Form.useForm<Registration>()
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<unknown>()
  const from = location.state?.from
  const destination = typeof from === 'string' && /^\/(?![\s/\\])/.test(from) ? from : '/labs'

  if (session.pending) return <Busy />
  if (session.user) return <Navigate to={destination} replace />

  async function submit(values: Registration) {
    const credentials = { username: values.username.trim(), password: values.password }
    let created = false
    setBusy(true)
    setError(undefined)
    try {
      if (registering) {
        await register({ ...credentials, displayName: values.displayName.trim(), email: values.email.trim() })
        created = true
      }
      const user = await login(credentials)
      session.setUser(user)
    } catch (failure) {
      if (created) {
        navigate('/login', { replace: true, state: { from: destination, created: true, username: credentials.username } })
      } else {
        setError(failure)
      }
    } finally {
      form.setFieldValue('password', '')
      setBusy(false)
    }
  }

  return <main className="auth-layout">
    <aside className="auth-aside">
      <div className="brand"><span className="brand-mark"><ExperimentOutlined /></span> ShawnLab</div>
      <div className="auth-intro">
        <span className="terminal-glyph" aria-hidden="true">&gt;_</span>
        <h1>Thực hành hạ tầng<br />trên trình duyệt</h1>
        <p>Mở bài lab, làm theo hướng dẫn và kiểm tra kết quả ngay trong ShawnLab.</p>
      </div>
    </aside>
    <section className="auth-main" aria-labelledby="auth-title">
      <div className="auth-card">
        <h2 id="auth-title">{registering ? 'Tạo tài khoản' : 'Đăng nhập'}</h2>
        <p className="muted">{registering ? 'Tạo tài khoản ShawnLab để bắt đầu thực hành.' : 'Sử dụng tài khoản ShawnLab của bạn.'}</p>
        <RequestError error={session.error} retry={session.reload} />
        <RequestError error={error} />
        {session.notice && !error && <Alert className="form-feedback" showIcon type="info" title={session.notice} />}
        {!registering && location.state?.created && <Alert className="form-feedback" showIcon type="success"
          title="Tài khoản đã được tạo. Đăng nhập để tiếp tục." />}
        <Form form={form} layout="vertical" onFinish={submit} disabled={busy} requiredMark={false}
          initialValues={{ username: location.state?.username }}>
          <Form.Item name="username" label="Tên đăng nhập" rules={[
            { required: true, whitespace: true, message: 'Nhập tên đăng nhập.' },
            ...(registering ? [{ pattern: /^[A-Za-z0-9_.-]{1,50}$/, message: 'Dùng chữ cái không dấu, chữ số, dấu chấm, gạch dưới hoặc gạch ngang.' }] : []),
          ]}>
            <Input autoComplete="username" maxLength={50} />
          </Form.Item>
          {registering && <>
            <Form.Item name="displayName" label="Tên hiển thị" rules={[{ required: true, whitespace: true, message: 'Nhập tên hiển thị.' }]}>
              <Input autoComplete="name" maxLength={150} />
            </Form.Item>
            <Form.Item name="email" label="Email" rules={[{ required: true, type: 'email', message: 'Nhập địa chỉ email hợp lệ.' }]}>
              <Input autoComplete="email" maxLength={255} />
            </Form.Item>
          </>}
          <Form.Item name="password" label="Mật khẩu" rules={[
            { required: true, whitespace: true, message: 'Nhập mật khẩu.' },
            ...(registering ? [{ min: 8, message: 'Mật khẩu cần ít nhất 8 ký tự.' }] : []),
          ]}>
            <Input.Password autoComplete={registering ? 'new-password' : 'current-password'} maxLength={128} />
          </Form.Item>
          <Button type="primary" htmlType="submit" size="large" block loading={busy} icon={<ArrowRightOutlined aria-hidden />} iconPlacement="end">
            {registering ? 'Tạo tài khoản' : 'Đăng nhập'}
          </Button>
        </Form>
        <p className="auth-switch">{registering ? 'Đã có tài khoản? ' : 'Chưa có tài khoản? '}
          <Link to={registering ? '/login' : '/register'} state={{ from: destination }} aria-disabled={busy}
            onClick={(event) => { if (busy) event.preventDefault() }}>
            {registering ? 'Đăng nhập' : 'Tạo tài khoản'}
          </Link>
        </p>
      </div>
    </section>
  </main>
}
