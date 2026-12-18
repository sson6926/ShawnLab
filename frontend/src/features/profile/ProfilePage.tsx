import { App, Avatar, Button, Card, Form, Input } from 'antd'
import { useMutation } from '@tanstack/react-query'
import { api } from '../../shared/api/client'
import { RequestError } from '../../shared/ui/Feedback'
import type { User } from '../auth/api'
import { useSession } from '../auth/session'

type ProfileFields = { displayName: string; avatarUrl?: string }
type PasswordFields = { currentPassword: string; newPassword: string; confirmPassword: string }

export default function ProfilePage() {
  const { user, setUser, endSession } = useSession()
  const { message } = App.useApp()
  const [passwordForm] = Form.useForm<PasswordFields>()
  const profile = useMutation({
    mutationFn: (fields: ProfileFields) => api<User>('/users/me', {
      method: 'PATCH', body: { displayName: fields.displayName.trim(), avatarUrl: fields.avatarUrl?.trim() || null },
    }),
    onSuccess: (updated) => {
      setUser(updated)
      void message.success('Đã cập nhật hồ sơ.')
    },
  })
  const password = useMutation({
    mutationFn: ({ currentPassword, newPassword }: PasswordFields) => api<void>('/users/me/password', {
      method: 'PUT', body: { currentPassword, newPassword },
    }),
    onSuccess: () => {
      passwordForm.resetFields()
      endSession('Đã đổi mật khẩu. Vui lòng đăng nhập lại.')
    },
  })

  if (!user) return null
  return <>
    <header className="page-heading"><h1>Hồ sơ cá nhân</h1><p>Quản lý thông tin hiển thị và mật khẩu của bạn.</p></header>
    <div className="profile-grid">
      <Card title="Thông tin cá nhân" className="surface">
        <div className="profile-identity"><Avatar size={52} src={user.avatarUrl}>{user.displayName.slice(0, 1).toLocaleUpperCase('vi')}</Avatar>
          <div><strong>{user.username}</strong><div className="muted">{user.email}</div></div>
        </div>
        <RequestError error={profile.error} />
        <Form<ProfileFields> key={user.id} layout="vertical" initialValues={{ displayName: user.displayName, avatarUrl: user.avatarUrl }}
          disabled={profile.isPending} onFinish={(fields) => profile.mutate(fields)}>
          <Form.Item name="displayName" label="Tên hiển thị" rules={[{ required: true, whitespace: true, message: 'Nhập tên hiển thị.' }]}>
            <Input maxLength={150} autoComplete="name" />
          </Form.Item>
          <Form.Item name="avatarUrl" label="URL ảnh đại diện" extra="Để trống để xóa ảnh đại diện."
            rules={[{ type: 'url', message: 'Nhập URL hợp lệ.' }]}>
            <Input placeholder="https://…" autoComplete="off" />
          </Form.Item>
          <Button type="primary" htmlType="submit" loading={profile.isPending}>Lưu hồ sơ</Button>
        </Form>
      </Card>
      <Card title="Đổi mật khẩu" className="surface">
        <RequestError error={password.error} />
        <Form<PasswordFields> form={passwordForm} layout="vertical" disabled={password.isPending} onFinish={(fields) => password.mutate(fields)}>
          <Form.Item name="currentPassword" label="Mật khẩu hiện tại" rules={[{ required: true, message: 'Nhập mật khẩu hiện tại.' }]}>
            <Input.Password maxLength={128} autoComplete="current-password" />
          </Form.Item>
          <Form.Item name="newPassword" label="Mật khẩu mới" rules={[{ required: true, whitespace: true, min: 8, message: 'Nhập mật khẩu mới có ít nhất 8 ký tự.' }]}>
            <Input.Password maxLength={128} autoComplete="new-password" />
          </Form.Item>
          <Form.Item name="confirmPassword" label="Nhập lại mật khẩu mới" dependencies={['newPassword']} rules={[
            { required: true, message: 'Nhập lại mật khẩu mới.' },
            ({ getFieldValue }) => ({ validator: (_, value) => !value || value === getFieldValue('newPassword')
              ? Promise.resolve() : Promise.reject(new Error('Hai mật khẩu mới không khớp.')) }),
          ]}>
            <Input.Password maxLength={128} autoComplete="new-password" />
          </Form.Item>
          <Button type="primary" htmlType="submit" loading={password.isPending}>Đổi mật khẩu</Button>
        </Form>
      </Card>
    </div>
  </>
}
