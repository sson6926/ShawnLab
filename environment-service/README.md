# ShawnLab Environment Service

Go service nhận lệnh qua RabbitMQ, lưu lifecycle trong PostgreSQL và cấp phát namespace + Pod trên K3s. Xem [hợp đồng Environment Service](../docs/environment-service.md) để biết trạng thái, API, event và quy tắc reset.

## Cấu hình

| Biến môi trường | Giá trị |
| --- | --- |
| `DATABASE_URL` | PostgreSQL 13+ với database/schema riêng. MVP khởi tạo schema khi startup. |
| `RABBITMQ_URL` | URL AMQP của vhost ShawnLab. Service khai báo các exchange và queue khi kết nối. |
| `BACKEND_API_TOKEN`, `GATEWAY_API_TOKEN` | Hai bí mật khác nhau, mỗi giá trị tối thiểu 32 byte. Gửi bằng header `Authorization: Bearer …` qua đường truyền nội bộ có TLS. |
| `CAPACITY_CPU_MILLICORES`, `CAPACITY_MEMORY_MIB`, `CAPACITY_PODS`, `CAPACITY_ENVIRONMENTS` | Ngân sách dương dành riêng cho lab. Startup kiểm tra cấu hình khớp với hàng `capacity_pools`; nếu đổi ngân sách, cập nhật ngân sách trong DB và cấu hình triển khai cùng đợt. |
| `PROVISION_TIMEOUT` | Mặc định `5m`, áp dụng riêng cho thời gian chờ capacity, provision và reset cleanup. |
| `HTTP_ADDR` | Mặc định `:8081`. |
| `KUBECONFIG` | Tệp kubeconfig khi chạy ngoài cluster. Trong cluster service dùng ServiceAccount. |

Service có `/livez` và `/readyz`. Readiness kiểm tra PostgreSQL để API có thể tiếp tục phục vụ truy vấn hiện trạng khi broker tạm thời mất kết nối. `/metrics` dùng token Backend và xuất số environment đang hoạt động, backlog reconcile/outbox, tuổi giai đoạn chờ lâu nhất và tài nguyên đang giữ.

## Gửi lệnh

Publish message persistent vào topic exchange `shawnlab.environment.commands` với routing key bằng `type`. Ví dụ sau dùng image chạy được với UID 1000 và khai báo shell cho logical node `workstation`.

```json
{
  "commandId": "provision-001",
  "type": "environment.provision.requested",
  "schemaVersion": 1,
  "environmentId": "env-001",
  "sessionId": "session-001",
  "payload": {
    "labVersionId": "v1",
    "ttlSeconds": 3600,
    "spec": {
      "nodes": [
        {
          "name": "workstation",
          "image": "busybox:1.37",
          "cpuMillicores": 100,
          "memoryMiB": 64,
          "command": ["sleep", "7200"],
          "terminalEnabled": true,
          "shell": ["/bin/sh"]
        }
      ]
    }
  }
}
```

Lifecycle được publish vào `shawnlab.environment.lifecycle`. Business Backend đọc durable queue `shawnlab.business.environment.lifecycle`. Mỗi Gateway replica cần queue lưu event của riêng nó. Lệnh không hợp lệ được chuyển vào `shawnlab.environment.commands.dead`. Lệnh hợp lệ bị từ chối theo trạng thái sẽ tạo `environment.command.rejected`.

Snapshot lab MVP nhận danh sách node với CPU, memory, image, command và shell. Pod chạy với UID/GID 1000, hạn chế capability, tắt service account token và dùng image cache với `IfNotPresent`. NetworkPolicy mặc định chặn cả ingress và egress của lab. Image cần hỗ trợ UID đã định và phải sẵn sàng mà không cần truy cập mạng từ trong container. Storage và cấu hình mạng theo từng lab chưa có trong hợp đồng v1.

## Chạy và triển khai

Chạy cục bộ từ thư mục này bằng `go run .` với bộ biến môi trường ở trên và kubeconfig trỏ vào cluster phát triển. Trên K3s, sử dụng [access.yaml](k8s/access.yaml) và [service.yaml](k8s/service.yaml). Manifest yêu cầu Kubernetes có `ValidatingAdmissionPolicy` v1. Tên ServiceAccount và namespace phải khớp với admission policies.

1. Build image từ thư mục này bằng `docker build -t shawnlab-environment-service:local .`. Đưa image vào registry mà K3s truy cập được hoặc nhập image vào containerd trên node, rồi đặt `image` trong Deployment cho phù hợp.
2. Áp dụng `k8s/access.yaml` và xác minh admission policies hoạt động trước khi chạy service. Gateway chỉ nhận quyền `pods/exec` qua RoleBinding được tạo trong từng namespace lab.
3. Tạo ConfigMap `environment-service-config` chứa các biến ngân sách và Secret `environment-service-secrets` chứa URL kết nối cùng hai API token trong namespace `shawnlab-system`. Áp dụng `k8s/service.yaml`. Service chỉ được expose bằng ClusterIP. Cấu hình TLS nội bộ theo hạ tầng đang dùng.

## Kiểm thử

`go test ./...` chạy kiểm thử Go. Cung cấp `TEST_DATABASE_URL` để bật kiểm thử lifecycle trên PostgreSQL. Thêm `TEST_RABBITMQ_URL` trỏ vào broker hoặc vhost riêng để kiểm thử giao lệnh và outbox. Thêm `TEST_KUBECONFIG` trỏ vào một K3s cluster dùng riêng cho kiểm thử đã áp dụng `k8s/access.yaml` để kiểm tra provision/reset/cleanup và phạm vi RBAC thực tế.
