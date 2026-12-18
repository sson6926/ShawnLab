# ShawnLab Terminal Gateway

Service Go độc lập kết nối trình duyệt với PTY trong Lab Pod qua `pods/exec`. Gateway giữ các kết nối trong RAM. Business Backend ký ticket Ed25519 có hạn 30 giây và dùng PostgreSQL để consume một lần, kể cả khi Gateway restart.

## Cấu hình

| Thành phần | Biến môi trường | Giá trị |
| --- | --- | --- |
| Business Backend | `TERMINAL_ENVIRONMENT_URL`, `TERMINAL_ENVIRONMENT_TOKEN` | Base URL và `BACKEND_API_TOKEN` của Environment Service |
| Business Backend | `TERMINAL_GATEWAY_TOKEN` | Token ít nhất 32 byte của API nội bộ kiểm tra quyền và consume |
| Business Backend | `TERMINAL_SIGNING_KEY`, `TERMINAL_WEBSOCKET_URL` | Đường dẫn tới file Ed25519 PKCS#8 PEM, và URL WSS đầy đủ đến `/ws/v1/terminal` |
| Gateway | `BUSINESS_BACKEND_URL`, `BACKEND_GATEWAY_TOKEN` | Base URL Backend và đúng giá trị `TERMINAL_GATEWAY_TOKEN` |
| Gateway | `ENVIRONMENT_SERVICE_URL`, `GATEWAY_API_TOKEN` | Base URL Environment Service và token dành cho Gateway |
| Gateway | `TICKET_PUBLIC_KEY` | Đường dẫn tới file Ed25519 public key PEM tương ứng |
| Gateway | `ALLOWED_ORIGINS` | Các HTTPS origin được phép, cách nhau bằng dấu phẩy |
| Gateway | `RABBITMQ_URL` | URL cùng vhost với Environment Service |
| Gateway | `MAX_CONNECTIONS`, `HTTP_ADDR`, `METRICS_TOKEN` | Tùy chọn. Mặc định 100 socket và `:8082`. Cấu hình token để bật `/metrics`. |

Private key chỉ mount vào Business Backend. Ví dụ tạo cặp key với `openssl genpkey -algorithm ED25519 -out ticket-private.pem` và `openssl pkey -in ticket-private.pem -pubout -out ticket-public.pem`. Lưu private key và token bằng cơ chế Secret của môi trường triển khai. Dùng TLS cho ingress và đường truyền service-to-service khi triển khai ngoài môi trường test.

## Luồng sử dụng

Luồng người học tự bắt đầu và nộp bài được mô tả trong [hướng dẫn demo MVP](../deploy/mvp/README.md). Luồng dưới đây dùng quyền terminal do admin cấp trực tiếp.

1. Gửi lệnh provision theo hợp đồng của Environment Service. Sau khi tạo environment, admin gọi `PUT /api/v1/admin/lab-sessions/{sessionId}/terminal-access` với `userId` và `environmentId`. Backend kiểm tra `sessionId` khớp snapshot Environment Service. Endpoint này dùng cookie admin và CSRF. Đây là điểm nối MVP với thao tác cấp phát hiện có.
2. Người học đăng nhập trên trang Terminal. Frontend gọi `GET /api/v1/auth/csrf` và dùng header nhận được để POST `{"node":"workstation"}` vào `/api/v1/lab-sessions/{sessionId}/terminal-tickets`.
3. Client mở WSS bằng URL được cấp, gửi text frame `{"type":"auth","ticket":"...","cols":80,"rows":24}` trong 5 giây. Sau `connected`, gửi và nhận byte terminal bằng binary frame. Dùng text frame `{"type":"resize","cols":100,"rows":45}` để resize. Khi nhận `closed`, đọc `reason`; kết nối mới cần ticket mới.
4. Admin thu hồi quyền bằng `DELETE /api/v1/admin/lab-sessions/{sessionId}/terminal-access`. Gateway kiểm tra lại quyền và target mỗi 30 giây, đóng phiên nếu kiểm tra thất bại. Mỗi replica có một RabbitMQ queue riêng để đóng sớm khi reset hoặc terminate.

MVP dùng shell trực tiếp. Đóng hoặc kết nối lại tạo vòng đời WebSocket và shell mới. Idle timeout 10 phút tính từ input gần nhất. Giới hạn mặc định là 5 phiên mỗi user, 5 mỗi môi trường và 3 mỗi node. Gateway chặn luồng I/O trong lúc mở exec và kiểm tra lại quyền cùng target trước khi chuyển sang `connected`.

## Chạy và kiểm thử

- Build image bằng `docker build -t shawnlab-terminal-gateway:local .` từ thư mục này.
- Dùng ServiceAccount và ClusterRole sẵn có trong [Environment Service](../environment-service/k8s/access.yaml). Tạo ConfigMap `terminal-gateway-config`, Secret `terminal-gateway-secrets` và ConfigMap `terminal-gateway-ticket-key` với file `ticket-public.pem` trong namespace `shawnlab-system`, sau đó áp dụng [manifest Gateway](k8s/service.yaml). Định tuyến riêng `/ws/v1/terminal` qua ingress WSS.
- Trang xterm.js nằm trong `frontend/`. Chạy `npm ci` và `npm run build`, phục vụ `dist/` cùng origin với các route `/api` của Business Backend để gửi cookie phiên và CSRF.
- Khi chạy `npm run dev` từ `frontend/`, Vite chuyển tiếp `/api` đến Business Backend tại `http://127.0.0.1:8080`. Đặt `BUSINESS_BACKEND_URL` trước khi chạy Vite nếu Backend dùng địa chỉ khác.
- Để thử shell trên cùng máy với Vite, Gateway có thể chạy với `HTTP_ADDR=127.0.0.1:8082`, `ALLOW_LOOPBACK_WS=true` và `ALLOWED_ORIGINS=http://127.0.0.1:5173`. Đặt `TERMINAL_ALLOW_LOOPBACK_WS=true` và `TERMINAL_WEBSOCKET_URL=ws://127.0.0.1:8082/ws/v1/terminal` ở Backend. Bản build frontend dùng WSS.
- `go test ./...` kiểm thử WebSocket, giới hạn vòng đời, resize, replay, reset và TTL. Đặt `TEST_KUBECONFIG` và `TEST_LAB_NAMESPACE` để thử PTY trên một Pod BusyBox tên `workstation`, container `main`, với RoleBinding cho Gateway. Backend dùng `mvn verify` để kiểm tra migration và consume ticket đồng thời trên PostgreSQL.
