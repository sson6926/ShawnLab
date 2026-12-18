import { ArrowLeftOutlined } from '@ant-design/icons'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { App, Button, Card, Descriptions, Form, Select, Space, Tag } from 'antd'
import { Link, useLocation, useParams } from 'react-router-dom'
import { api } from '../../../shared/api/client'
import { Busy, RequestError } from '../../../shared/ui/Feedback'
import type { User, UserStatus } from '../../auth/api'
import { useSession } from '../../auth/session'
import { userAdminKey, userStatuses, UserStatusTag } from './UsersPage'

function formatDate(value: string | null) {
  return value ? new Date(value).toLocaleString('vi-VN') : '—'
}

export default function UserDetailPage() {
  const { id = '' } = useParams()
  const path = `/admin/users/${encodeURIComponent(id)}`
  const key = [...userAdminKey, 'detail', id]
  const listQuery = useLocation().state?.listQuery
  const client = useQueryClient()
  const { user: currentUser, reload } = useSession()
  const { message, modal } = App.useApp()
  const details = useQuery({ queryKey: key, queryFn: ({ signal }) => api<User>(path, { signal }) })
  const update = useMutation({
    mutationFn: (change: { status: UserStatus } | { roles: string[] }) => 'status' in change
      ? api<User>(`${path}/status`, { method: 'PATCH', body: change })
      : api<User>(`${path}/roles`, { method: 'PUT', body: change }),
    onSuccess: (updated) => {
      client.setQueryData(key, updated)
      void client.invalidateQueries({ queryKey: [...userAdminKey, 'list'] })
      if (updated.id === currentUser?.id) reload()
      void message.success('Đã cập nhật người dùng.')
    },
  })

  if (details.isPending) return <Busy />
  if (!details.data) return <RequestError error={details.error} retry={() => void details.refetch()} />
  const user = details.data
  const roleOptions = Array.from(new Set(['USER', 'ADMIN', ...user.roles])).map((role) => ({ value: role, label: role }))

  return <>
    <header className="page-heading">
      <Link to={{ pathname: '/admin/users', search: typeof listQuery === 'string' ? listQuery : '' }} className="back-link"><ArrowLeftOutlined aria-hidden /> Người dùng</Link>
      <h1>{user.displayName}</h1><p>@{user.username}</p>
    </header>
    <RequestError error={update.error} />
    <div className="profile-grid">
      <Card title="Thông tin tài khoản" className="surface">
        <Descriptions column={1} items={[
          { key: 'id', label: 'ID', children: <span className="break-text">{user.id}</span> },
          { key: 'email', label: 'Email', children: user.email },
          { key: 'status', label: 'Trạng thái', children: <UserStatusTag status={user.status} /> },
          { key: 'roles', label: 'Vai trò', children: <Space wrap>{user.roles.map((role) => <Tag key={role}>{role}</Tag>)}</Space> },
          { key: 'created', label: 'Ngày tạo', children: formatDate(user.createdAt) },
          { key: 'login', label: 'Đăng nhập gần nhất', children: formatDate(user.lastLoginAt) },
        ]} />
      </Card>
      <Card title="Trạng thái và vai trò" className="surface">
        <Form<{ status: UserStatus }> key={user.status} layout="vertical" initialValues={{ status: user.status }} disabled={update.isPending}
          onFinish={(change) => { if (change.status !== user.status) modal.confirm({
            title: 'Cập nhật trạng thái?', content: `Đặt trạng thái thành ${userStatuses[change.status]}.`,
            onOk: () => update.mutateAsync(change),
          }) }}>
          <Form.Item name="status" label="Trạng thái tài khoản" rules={[{ required: true }]}>
            <Select options={Object.entries(userStatuses).map(([value, label]) => ({ value, label }))} />
          </Form.Item>
          <Button htmlType="submit">Lưu trạng thái</Button>
        </Form>
        <Form<{ roles: string[] }> className="stack-form" key={user.roles.join(',')} layout="vertical" initialValues={{ roles: user.roles }} disabled={update.isPending}
          onFinish={({ roles }) => modal.confirm({
            title: 'Cập nhật vai trò?', content: `Vai trò sau khi cập nhật: ${roles.length ? roles.join(', ') : 'Không có'}.`,
            onOk: () => update.mutateAsync({ roles }),
          })}>
          <Form.Item name="roles" label="Vai trò" extra="Danh sách này sẽ thay thế toàn bộ vai trò hiện tại.">
            <Select mode="multiple" options={roleOptions} />
          </Form.Item>
          <Button type="primary" htmlType="submit">Lưu vai trò</Button>
        </Form>
      </Card>
    </div>
  </>
}
