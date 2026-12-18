import { Button, Card, Form, Input } from 'antd'
import { useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import TerminalPanel from './TerminalPanel'

type Target = { sessionId: string; node: string }

export default function ManualTerminalPage() {
  const [params] = useSearchParams()
  const [target, setTarget] = useState<(Target & { attempt: number })>()

  return <>
    <header className="page-heading">
      <h1>Kết nối terminal</h1>
      <p>Nhập mã phiên do quản trị viên cấp và tên node cần kết nối.</p>
    </header>
    <Card className="surface form-card">
      <Form<Target> layout="vertical" initialValues={{ sessionId: params.get('session') ?? '', node: 'workstation' }}
        onFinish={(value) => setTarget((previous) => ({
          sessionId: value.sessionId.trim(), node: value.node.trim(), attempt: (previous?.attempt ?? 0) + 1,
        }))}>
        <Form.Item name="sessionId" label="Mã phiên" rules={[{ required: true, whitespace: true, message: 'Nhập mã phiên.' }]}>
          <Input maxLength={128} autoComplete="off" />
        </Form.Item>
        <Form.Item name="node" label="Node" rules={[{ required: true, whitespace: true, message: 'Nhập tên node.' }]}>
          <Input maxLength={32} autoComplete="off" />
        </Form.Item>
        <Button type="primary" htmlType="submit">Mở terminal</Button>
      </Form>
    </Card>
    {target && <div className="terminal-section">
      <TerminalPanel key={target.attempt} sessionId={target.sessionId} node={target.node} autoConnect />
    </div>}
  </>
}
