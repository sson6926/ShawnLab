import { Alert, Button, Spin } from 'antd'
import { errorMessage } from '../api/client'

export function Busy() {
  return <div className="center-state" role="status"><Spin /> <span>Đang tải…</span></div>
}

export function RequestError({ error, retry }: { error: unknown; retry?: () => void }) {
  if (!error) return null
  return <Alert className="form-feedback" showIcon type="error" title={errorMessage(error)}
    action={retry && <Button size="small" onClick={retry}>Thử lại</Button>} />
}
