import { useMutation } from '@tanstack/react-query'
import { Alert, App, Button, Card, Form, Input } from 'antd'
import { api } from '../../../shared/api/client'
import { RequestError } from '../../../shared/ui/Feedback'
import { sessionPath } from '../../labs/api'

type Binding = { sessionId: string; environmentId: string; userId: string }
type Change = { type: 'bind'; values: Binding } | { type: 'revoke'; values: Pick<Binding, 'sessionId'> }

const required = [{ required: true, whitespace: true, message: 'Nhập mã định danh.' }]

export default function TerminalAccessPage() {
  const { modal } = App.useApp()
  const change = useMutation({
    mutationFn: ({ type, values }: Change) => {
      const target = `/admin${sessionPath(values.sessionId.trim())}/terminal-access`
      return type === 'bind' ? api<void>(target, {
        method: 'PUT', body: { environmentId: values.environmentId.trim(), userId: values.userId.trim() },
      }) : api<void>(target, { method: 'DELETE' })
    },
  })

  return <>
    <header className="page-heading"><h1>Quyền terminal</h1><p>Cấp hoặc thu hồi quyền truy cập terminal cho một phiên đã có.</p></header>
    <RequestError error={change.error} />
    {change.isSuccess && <Alert className="form-feedback" showIcon type="success"
      title={change.variables.type === 'bind' ? 'Đã cấp quyền terminal.' : 'Đã thu hồi quyền terminal.'} />}
    <div className="profile-grid">
      <Card title="Cấp quyền" className="surface">
        <Form<Binding> name="terminal-bind" layout="vertical" disabled={change.isPending} onFinish={(values) => change.mutate({ type: 'bind', values })}>
          <Form.Item name="sessionId" label="Mã phiên" rules={required}><Input maxLength={128} /></Form.Item>
          <Form.Item name="environmentId" label="Mã môi trường" rules={required}><Input maxLength={128} /></Form.Item>
          <Form.Item name="userId" label="ID người dùng" rules={[
            ...required, { pattern: /^[\da-f]{8}(?:-[\da-f]{4}){3}-[\da-f]{12}$/i, message: 'Nhập ID người dùng dạng UUID.' },
          ]}><Input maxLength={36} /></Form.Item>
          <Button type="primary" htmlType="submit" loading={change.isPending && change.variables.type === 'bind'}>Cấp quyền terminal</Button>
        </Form>
      </Card>
      <Card title="Thu hồi quyền" className="surface">
        <Form<Pick<Binding, 'sessionId'>> name="terminal-revoke" layout="vertical" disabled={change.isPending} onFinish={(values) => modal.confirm({
          title: 'Thu hồi quyền terminal?', content: `Phiên ${values.sessionId.trim()} sẽ mất quyền truy cập terminal.`,
          okText: 'Thu hồi', cancelText: 'Hủy', okButtonProps: { danger: true },
          onOk: () => change.mutateAsync({ type: 'revoke', values }),
        })}>
          <Form.Item name="sessionId" label="Mã phiên cần thu hồi" rules={required}><Input maxLength={128} /></Form.Item>
          <Button danger htmlType="submit">Thu hồi quyền terminal</Button>
        </Form>
      </Card>
    </div>
  </>
}
