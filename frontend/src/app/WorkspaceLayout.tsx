import { AppstoreOutlined, CodeOutlined, ExperimentOutlined, LogoutOutlined, MenuOutlined,
  PlusSquareOutlined, SafetyCertificateOutlined, TeamOutlined, UserOutlined } from '@ant-design/icons'
import { useMutation } from '@tanstack/react-query'
import { Avatar, Button, Drawer, Dropdown, Tag } from 'antd'
import { useState } from 'react'
import { Link, NavLink, Outlet } from 'react-router-dom'
import { RequestError } from '../shared/ui/Feedback'
import { logout } from '../features/auth/api'
import { useSession } from '../features/auth/session'
import { labPath, useActiveSession } from '../features/labs/api'

const learnerLinks = [
  { path: '/labs', text: 'Thư viện bài lab', icon: <AppstoreOutlined aria-hidden /> },
  { path: '/terminal', text: 'Terminal', icon: <CodeOutlined aria-hidden /> },
  { path: '/profile', text: 'Hồ sơ cá nhân', icon: <UserOutlined aria-hidden /> },
]
const adminLinks = [
  { path: '/admin/users', text: 'Người dùng', icon: <TeamOutlined aria-hidden /> },
  { path: '/admin/labs/new', text: 'Tạo bài lab', icon: <PlusSquareOutlined aria-hidden /> },
  { path: '/admin/terminal-access', text: 'Quyền terminal', icon: <SafetyCertificateOutlined aria-hidden /> },
]

function Navigation({ admin, onNavigate }: { admin: boolean; onNavigate?: () => void }) {
  const renderLinks = (links: typeof learnerLinks) => links.map(({ path, icon, text }) => <NavLink key={path} to={path} onClick={onNavigate}>
    {icon}<span>{text}</span>
  </NavLink>)
  return <nav className="navigation" aria-label="Điều hướng chính">
    <div className="navigation-label">Không gian học</div>
    {renderLinks(learnerLinks)}
    {admin && <><div className="navigation-label">Quản trị</div>{renderLinks(adminLinks)}</>}
  </nav>
}

export default function WorkspaceLayout() {
  const { user, endSession } = useSession()
  const [open, setOpen] = useState(false)
  const active = useActiveSession(true).data
  const signOut = useMutation({ mutationFn: logout, onSuccess: () => endSession('Đã đăng xuất.') })
  if (!user) return null
  const admin = user.roles.includes('ADMIN')

  return <div className="workspace-layout">
    <a className="skip-link" href="#workspace-main">Đến nội dung chính</a>
    <aside className="workspace-sidebar">
      <Link to="/labs" className="brand"><span className="brand-mark"><ExperimentOutlined /></span> ShawnLab</Link>
      <Navigation admin={admin} />
    </aside>
    <div className="workspace-main">
      <header className="workspace-header">
        <Button className="mobile-menu" type="text" aria-label="Mở điều hướng" icon={<MenuOutlined />} onClick={() => setOpen(true)} />
        <span className="mobile-brand">ShawnLab</span>
        <div className="workspace-actions">
          {active && active.status !== 'TERMINATED' && <Link className="active-link" to={labPath(active.slug)}><Tag color="green">Phiên đang chạy</Tag></Link>}
          <Dropdown trigger={['click']} menu={{ items: [
            { key: 'profile', label: <Link to="/profile">Hồ sơ cá nhân</Link>, icon: <UserOutlined /> },
            { key: 'logout', label: 'Đăng xuất', icon: <LogoutOutlined />, disabled: signOut.isPending, onClick: () => signOut.mutate() },
          ] }}>
            <Button className="account-button" type="text" aria-label="Tài khoản" icon={<Avatar size={28} src={user.avatarUrl}>{user.displayName.slice(0, 1).toLocaleUpperCase('vi')}</Avatar>}>
              <span>{user.displayName}</span>
            </Button>
          </Dropdown>
        </div>
      </header>
      <Drawer className="mobile-drawer" title="ShawnLab" placement="left" size={280} open={open} onClose={() => setOpen(false)}>
        {open && <Navigation admin={admin} onNavigate={() => setOpen(false)} />}
      </Drawer>
      <main className="workspace-content" id="workspace-main" tabIndex={-1}>
        <RequestError error={signOut.error} />
        <Outlet />
      </main>
    </div>
  </div>
}
