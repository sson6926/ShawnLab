# ShawnLab Frontend

React, TypeScript, Vite, Ant Design và xterm.js. Bản triển khai được phục vụ qua Caddy.

## Chạy local

Dùng Node.js 24 và chạy từ thư mục `frontend`.

```powershell
npm ci
npm run dev -- --host 127.0.0.1 --port 5173 --strictPort
```

Mở `http://127.0.0.1:5173`. Vite chuyển tiếp `/api` đến Business Backend tại `http://127.0.0.1:8080`. Đặt biến `BUSINESS_BACKEND_URL` trước khi khởi động Vite nếu Backend ở địa chỉ khác. Trình duyệt kết nối terminal theo URL Gateway do Backend trả về. Để chạy shell local, dùng cấu hình loopback trong [Terminal Gateway](../terminal-gateway/README.md). Bản triển khai dùng HTTPS cho trang và WSS cho terminal.

## Kiểm tra

```powershell
npm run typecheck
npx playwright install chromium
npm run test:e2e
npm run build
```

Playwright chạy bản build với API giả lập. Để kiểm tra terminal, cấp phát và chấm bài bằng dịch vụ thật, dùng [demo K3s](../deploy/mvp/README.md). Từ thư mục gốc, build image bằng `docker build -t shawnlab-web:mvp frontend`.

## Tổ chức mã nguồn

- `src/app` chứa điều hướng và bố cục chung cho người đã đăng nhập.
- `src/features` chứa màn hình, kiểu dữ liệu và logic theo từng nghiệp vụ. Các chức năng quản trị nằm trong `features/admin`.
- `src/shared` chứa HTTP client, xử lý lỗi và thành phần dùng chung. Đặt logic nghiệp vụ trong `features` và dùng HTTP client cho các yêu cầu cùng origin.
