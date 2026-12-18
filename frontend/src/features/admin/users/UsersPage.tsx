import { useQuery, keepPreviousData } from '@tanstack/react-query'
import { Space, Table, Tag } from 'antd'
import { Link, useSearchParams } from 'react-router-dom'
import { api } from '../../../shared/api/client'
import { RequestError } from '../../../shared/ui/Feedback'
import type { User, UserStatus } from '../../auth/api'

export const userStatuses: Record<UserStatus, string> = {
  ACTIVE: 'Hoạt động', SUSPENDED: 'Tạm khóa', DEACTIVATED: 'Vô hiệu hóa',
}

export function UserStatusTag({ status }: { status: UserStatus }) {
  return <Tag color={status === 'ACTIVE' ? 'green' : status === 'SUSPENDED' ? 'orange' : 'default'}>{userStatuses[status]}</Tag>
}

type UserPage = { content: User[]; page: number; size: number; totalElements: number; totalPages: number }

export const userAdminKey = ['admin', 'users'] as const
const pageSizes = [10, 20, 50, 100]

export default function UsersPage() {
  const [params, setParams] = useSearchParams()
  const requestedPage = Number(params.get('page') ?? 1)
  const requestedSize = Number(params.get('size') ?? 20)
  const page = Number.isInteger(requestedPage) ? Math.max(1, Math.min(1000001, requestedPage)) : 1
  const size = pageSizes.includes(requestedSize) ? requestedSize : 20
  const users = useQuery({
    queryKey: [...userAdminKey, 'list', page, size],
    queryFn: ({ signal }) => api<UserPage>(`/admin/users?page=${page - 1}&size=${size}`, { signal }),
    placeholderData: keepPreviousData,
  })

  return <>
    <header className="page-heading"><h1>Quản lý người dùng</h1><p>Xem tài khoản, trạng thái và vai trò.</p></header>
    <RequestError error={users.error} retry={() => void users.refetch()} />
    <Table<User> className="surface admin-table" rowKey="id" dataSource={users.data?.content} loading={users.isFetching}
      scroll={{ x: 690 }} locale={{ emptyText: 'Chưa có người dùng.' }}
      pagination={{ current: page, pageSize: size, total: users.data?.totalElements ?? 0, showSizeChanger: true, pageSizeOptions: pageSizes,
        onChange: (nextPage, nextSize) => setParams({ page: String(size === nextSize ? nextPage : 1), size: String(nextSize) }) }}
      columns={[
        { title: 'Người dùng', key: 'name', render: (_, user) => <div><strong>{user.displayName}</strong><div className="muted">@{user.username}</div></div> },
        { title: 'Email', dataIndex: 'email' },
        { title: 'Trạng thái', dataIndex: 'status', render: (status: UserStatus) => <UserStatusTag status={status} /> },
        { title: 'Vai trò', dataIndex: 'roles', render: (roles: string[]) => <Space wrap size={2}>{roles.map((role) => <Tag key={role}>{role}</Tag>)}</Space> },
        { title: 'Thao tác', key: 'action', render: (_, user) => <Link to={`/admin/users/${user.id}`} state={{ listQuery: `?${params}` }}>Xem chi tiết</Link> },
      ]} />
  </>
}
