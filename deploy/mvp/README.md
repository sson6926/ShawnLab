# Demo ShawnLab trên K3s dev

Luồng demo dùng một bài lab mẫu, một PostgreSQL với hai database `business` và `environments`, cùng một RabbitMQ vhost dành cho ShawnLab. K3s cần hỗ trợ `ValidatingAdmissionPolicy` v1. Ví dụ dưới đây dùng `https://127.0.0.1:8443` qua port-forward và chạy các lệnh từ thư mục gốc repo.

## Build và nạp image

Để bật reset và checker `FILE_TEXT_EQUALS`, build thêm runner bằng `docker build -t shawnlab-lab-runner:v1 environment-service/runner` và nạp image này lên node dùng để chạy bài lab. Cập nhật Environment Service và Terminal Gateway trước, sau đó cập nhật Business Backend có migration mới. Đặt `LABS_RESET_ENABLED=true` và `LABS_FILE_CHECKS_ENABLED=true` trong `business-backend-config`, rồi khởi động lại Business Backend để áp dụng cấu hình. Profile `busybox-basic` dùng runner với thư mục bài tập `/tmp`. Profile `busybox-legacy` dùng BusyBox và bộ chấm của bài seed cũ.

Luồng soạn lab, reset, chấm bài và vận hành phiên được mô tả trong [hợp đồng API hoàn thiện backend](../../docs/backend-completion-plan.md).

```sh
docker build -t shawnlab-backend:mvp backend
docker build -t shawnlab-web:mvp frontend
docker build -t shawnlab-environment-service:local environment-service
docker build -t shawnlab-terminal-gateway:local terminal-gateway
kubectl apply -f environment-service/k8s/access.yaml
```

Đưa bốn image lên registry K3s truy cập được và cập nhật tên image trong manifest, hoặc dùng `docker save` và `k3s ctr images import` trên node. Pod lab dùng `busybox:1.37`. Node cần kéo được image này hoặc đã nạp trước.

## Cấu hình namespace `shawnlab-system`

Tạo ConfigMap và Secret với các tên và trường bên dưới. Các URL ví dụ dùng tên Service trong cùng namespace.

| Tài nguyên | Các trường |
| --- | --- |
| ConfigMap `environment-service-config` | `CAPACITY_CPU_MILLICORES=500`, `CAPACITY_MEMORY_MIB=512`, `CAPACITY_PODS=4`, `CAPACITY_ENVIRONMENTS=4` |
| Secret `environment-service-secrets` | `DATABASE_URL` tới DB `environments`, `RABBITMQ_URL`, `BACKEND_API_TOKEN`, `GATEWAY_API_TOKEN` |
| ConfigMap `business-backend-config` | `DB_URL` là JDBC URL tới DB `business`, `TERMINAL_ENVIRONMENT_URL=http://environment-service:8081`, `LABS_GATEWAY_URL=http://terminal-gateway:8082`, `TERMINAL_WEBSOCKET_URL=wss://127.0.0.1:8443/ws/v1/terminal` |
| Secret `business-backend-secrets` | `DB_USER`, `DB_PASSWORD`, `RABBITMQ_URL`, `TERMINAL_ENVIRONMENT_TOKEN` khớp `BACKEND_API_TOKEN`, `TERMINAL_GATEWAY_TOKEN`, `LABS_VALIDATION_TOKEN` |
| ConfigMap `terminal-gateway-config` | `BUSINESS_BACKEND_URL=http://business-backend:8080`, `ENVIRONMENT_SERVICE_URL=http://environment-service:8081`, `ALLOWED_ORIGINS=https://127.0.0.1:8443` |
| Secret `terminal-gateway-secrets` | `RABBITMQ_URL`, `BACKEND_GATEWAY_TOKEN` khớp `TERMINAL_GATEWAY_TOKEN`, `GATEWAY_API_TOKEN`, `LABS_VALIDATION_TOKEN` khớp Backend |

Mỗi token dịch vụ có ít nhất 32 byte. Tạo cặp khóa terminal mới và dùng chứng chỉ TLS hợp lệ cho origin demo. Với chứng chỉ dev, đưa CA ký chứng chỉ vào kho tin cậy của trình duyệt và thêm IP `127.0.0.1` vào SAN của chứng chỉ.

```sh
openssl genpkey -algorithm ED25519 -out ticket-private.pem
openssl pkey -in ticket-private.pem -pubout -out ticket-public.pem
kubectl -n shawnlab-system create secret generic business-backend-ticket-key --from-file=ticket-private.pem
kubectl -n shawnlab-system create configmap terminal-gateway-ticket-key --from-file=ticket-public.pem
kubectl -n shawnlab-system create secret tls shawnlab-web-tls --cert=tls.crt --key=tls.key
kubectl apply -f environment-service/k8s/service.yaml
kubectl -n shawnlab-system rollout status deployment/environment-service
kubectl apply -f terminal-gateway/k8s/service.yaml -f deploy/mvp/web.yaml
kubectl -n shawnlab-system rollout status deployment/business-backend
kubectl -n shawnlab-system rollout status deployment/terminal-gateway
kubectl -n shawnlab-system rollout status deployment/shawnlab-web
kubectl -n shawnlab-system port-forward svc/shawnlab-web 8443:8443
```

Nếu dùng origin khác, cập nhật URL WebSocket, origin của Gateway và chứng chỉ cho cùng địa chỉ. Caddy chuyển tiếp `/api/*` và `/ws/v1/terminal`. Endpoint chấm bài chỉ dùng qua Service nội bộ. Backend dùng một replica vì cookie phiên liên kết với phiên đăng nhập trong bộ nhớ của tiến trình.

## Seed bài mẫu và chạy thử

Đăng ký một tài khoản vận hành rồi cấp role `ADMIN` theo [hướng dẫn Backend](../../backend/README.md#cấp-quyền-cho-quản-trị-viên-đầu-tiên). Sau khi Backend áp dụng migration, chạy seed với username chính xác trong DB `business`. Có thể chạy lại lệnh seed cho cùng dữ liệu.

```sh
psql "$BUSINESS_DATABASE_URL" -v admin_username=demo-admin -f deploy/mvp/seed-sample.sql
```

1. Mở `https://127.0.0.1:8443`, đăng nhập bằng tài khoản người học, chọn **Làm quen với terminal** rồi bấm **Bắt đầu**. Sau khi terminal mở, tải lại trang để xác nhận phiên vẫn xuất hiện.
2. Bấm **Nộp bài** khi chưa tạo tệp và kiểm tra kết quả **Chưa đạt**. Chạy `printf '%s\n' hello-shawnlab > /tmp/shawnlab-answer.txt` trong terminal, rồi nộp lại để nhận **Đạt**.
3. Bấm **Kết thúc lab**. Kiểm tra terminal đóng, trạng thái chuyển sang **Đã kết thúc lab** và namespace của lượt đó biến mất.

Khi xử lý lỗi, xem log của `business-backend`, `environment-service` và `terminal-gateway` trong namespace `shawnlab-system`. Nếu Backend đang chờ gửi lệnh, kiểm tra RabbitMQ và các hàng chưa có `published_at` trong `lab_environment_commands`. Nếu môi trường chuyển sang lỗi, dùng **Kết thúc lab** để yêu cầu dọn tài nguyên rồi thử lại.
