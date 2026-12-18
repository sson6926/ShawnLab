import { useMutation } from '@tanstack/react-query'
import { Alert, Button, Card, Form, Input, Select } from 'antd'
import { api } from '../../../shared/api/client'
import { RequestError } from '../../../shared/ui/Feedback'
import { difficulties, type Difficulty } from '../../labs/api'

type Draft = { title: string; slug: string; difficulty: Difficulty; description?: string; thumbnailUrl?: string }
type CreatedLab = { labId: string; versionId: string }

export default function CreateLabPage() {
  const [form] = Form.useForm<Draft>()
  const create = useMutation({
    mutationFn: (input: Draft) => api<CreatedLab>('/admin/labs', {
      method: 'POST', body: {
        ...input, title: input.title.trim(), description: input.description?.trim() || undefined,
        thumbnailUrl: input.thumbnailUrl?.trim() || undefined,
      },
    }),
    onSuccess: () => form.resetFields(),
  })

  return <>
    <header className="page-heading"><h1>Tạo bài lab</h1><p>Tạo bản nháp đầu tiên cho bài lab.</p></header>
    <Card className="surface form-card">
      <RequestError error={create.error} />
      {create.data && <Alert className="form-feedback" showIcon type="success" title="Đã tạo bài lab nháp"
        description={<div className="break-text">Lab ID <code>{create.data.labId}</code><br />Version ID <code>{create.data.versionId}</code></div>} />}
      <Form<Draft> form={form} layout="vertical" disabled={create.isPending} onFinish={(value) => create.mutate(value)}>
        <Form.Item name="title" label="Tiêu đề" rules={[{ required: true, whitespace: true, message: 'Nhập tiêu đề bài lab.' }]}>
          <Input maxLength={255} />
        </Form.Item>
        <Form.Item name="slug" label="Đường dẫn (slug)" rules={[
          { required: true, message: 'Nhập đường dẫn.' },
          { pattern: /^[a-z0-9]+(?:-[a-z0-9]+)*$/, message: 'Dùng chữ thường không dấu và chữ số, phân tách bằng dấu gạch ngang.' },
        ]}>
          <Input maxLength={150} placeholder="lam-quen-voi-terminal" />
        </Form.Item>
        <Form.Item name="difficulty" label="Độ khó" rules={[{ required: true, message: 'Chọn độ khó.' }]}>
          <Select options={Object.entries(difficulties).map(([value, label]) => ({ value, label }))} />
        </Form.Item>
        <Form.Item name="description" label="Mô tả"><Input.TextArea rows={4} /></Form.Item>
        <Form.Item name="thumbnailUrl" label="URL ảnh đại diện" rules={[{ type: 'url', message: 'Nhập URL hợp lệ.' }]}>
          <Input placeholder="https://…" />
        </Form.Item>
        <Button type="primary" htmlType="submit" loading={create.isPending}>Tạo bản nháp</Button>
      </Form>
    </Card>
  </>
}
