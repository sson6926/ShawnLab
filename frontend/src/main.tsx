import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { App, ConfigProvider } from 'antd'
import viVN from 'antd/locale/vi_VN'
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { BrowserRouter } from 'react-router-dom'
import { AppRoutes } from './app/routes'
import { SessionProvider } from './features/auth/session'
import { ApiError } from './shared/api/client'
import 'antd/dist/reset.css'
import './shared/styles/global.css'

const queryClient = new QueryClient({ defaultOptions: {
  queries: {
    staleTime: 5000,
    retry: (failureCount, error) => failureCount < 1 && !(error instanceof ApiError && error.status < 500),
  },
} })

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <ConfigProvider locale={viVN} theme={{ token: {
      colorPrimary: '#176b53', colorInfo: '#176b53', colorText: '#162b28', colorTextSecondary: '#536763',
      fontFamily: 'Inter, "Segoe UI", system-ui, sans-serif', borderRadius: 9, controlHeight: 40,
    } }}>
      <App>
        <QueryClientProvider client={queryClient}>
          <BrowserRouter>
            <SessionProvider><AppRoutes /></SessionProvider>
          </BrowserRouter>
        </QueryClientProvider>
      </App>
    </ConfigProvider>
  </StrictMode>,
)
