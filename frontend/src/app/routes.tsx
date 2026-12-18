import { Result } from 'antd'
import { lazy, Suspense } from 'react'
import { Link, Navigate, Outlet, Route, Routes, useLocation } from 'react-router-dom'
import AuthPage from '../features/auth/AuthPage'
import { useSession } from '../features/auth/session'
import { Busy, RequestError } from '../shared/ui/Feedback'
import WorkspaceLayout from './WorkspaceLayout'

const Catalog = lazy(() => import('../features/labs/LabCatalogPage'))
const LabDetail = lazy(() => import('../features/labs/LabDetailPage'))
const ManualTerminal = lazy(() => import('../features/terminal/ManualTerminalPage'))
const Profile = lazy(() => import('../features/profile/ProfilePage'))
const Users = lazy(() => import('../features/admin/users/UsersPage'))
const UserDetail = lazy(() => import('../features/admin/users/UserDetailPage'))
const CreateLab = lazy(() => import('../features/admin/labs/CreateLabPage'))
const TerminalAccess = lazy(() => import('../features/admin/terminal-access/TerminalAccessPage'))

function RequireSession() {
  const { user, pending, error, reload } = useSession()
  const location = useLocation()
  if (pending) return <Busy />
  if (error && !user) return <main className="route-error"><RequestError error={error} retry={reload} />
    <Link to="/login">Về trang đăng nhập</Link></main>
  if (!user) return <Navigate to="/login" state={{ from: location.pathname + location.search }} replace />
  return <Outlet />
}

function RequireAdmin() {
  const { user } = useSession()
  return user?.roles.includes('ADMIN') ? <Outlet /> : <Result status="403" title="Bạn không có quyền quản trị"
    extra={<Link to="/labs">Về thư viện bài lab</Link>} />
}

function Home() {
  const { search } = useLocation()
  return <Navigate replace to={new URLSearchParams(search).has('session') ? `/terminal${search}` : '/labs'} />
}

export function AppRoutes() {
  return <Suspense fallback={<Busy />}>
    <Routes>
      <Route index element={<Home />} />
      <Route path="login" element={<AuthPage key="login" />} />
      <Route path="register" element={<AuthPage key="register" registering />} />
      <Route element={<RequireSession />}>
        <Route element={<WorkspaceLayout />}>
          <Route path="labs" element={<Catalog />} />
          <Route path="labs/:slug" element={<LabDetail />} />
          <Route path="terminal" element={<ManualTerminal />} />
          <Route path="profile" element={<Profile />} />
          <Route path="admin" element={<RequireAdmin />}>
            <Route index element={<Navigate replace to="/admin/users" />} />
            <Route path="users" element={<Users />} />
            <Route path="users/:id" element={<UserDetail />} />
            <Route path="labs/new" element={<CreateLab />} />
            <Route path="terminal-access" element={<TerminalAccess />} />
          </Route>
          <Route path="*" element={<Result status="404" title="Không tìm thấy trang" extra={<Link to="/labs">Về thư viện bài lab</Link>} />} />
        </Route>
      </Route>
    </Routes>
  </Suspense>
}
