# Kiến trúc ShawnLab

Business Backend, Environment Service và Terminal Gateway triển khai độc lập trên cùng K3s cluster. Business Backend dùng Spring Boot. Hai service hạ tầng dùng Go và client-go. Validation Worker thực thi chấm bài qua giao diện nội bộ.

```mermaid
flowchart LR
    FE[Frontend] -->|REST| BE[Business Backend]
    FE <-->|WebSocket| TG[Terminal Gateway]
    BE -->|Commands| MQ[RabbitMQ]
    MQ -->|Commands| ES[Environment Service]
    ES -->|Lifecycle events| MQ
    MQ -->|Lifecycle events| BE
    MQ -->|Lifecycle events| TG
    BE -->|Resolve environment| ES
    TG -->|Resolve terminal target| ES
    TG -->|Revalidate access| BE
    ES --> DB[(PostgreSQL)]
    ES -->|Manage lab resources| K[K3s API Server]
    TG <-->|pods/exec| K
    K <--> P[Lab Pod]
```

| Thành phần | Dữ liệu sở hữu | Exposure |
| --- | --- | --- |
| Business Backend | Phiên lab, người sở hữu và quyền truy cập | Public REST, API service-to-service nội bộ |
| Environment Service | Lifecycle, thời hạn, generation và ánh xạ logical node → Pod | Nội bộ |
| Terminal Gateway | Trạng thái kết nối WebSocket và luồng exec trong RAM | Public WebSocket |
| Kubernetes | Trạng thái tài nguyên và Pod thực tế | Nội bộ |
| Lab Container | Tiến trình shell | Qua Gateway |

## Hợp đồng Terminal Gateway

1. Frontend xin ticket qua Business Backend bằng phiên đăng nhập hiện tại và CSRF. Backend kiểm tra quyền truy cập lab rồi lấy generation hiện tại từ Environment Service. Ticket ký bất đối xứng chứa `jti`, `sub`, `sessionId`, `environmentId`, `generation`, `node`, `aud=terminal-gateway` và `exp`.
2. Gateway kiểm tra Origin và nhận ticket trong thông điệp xác thực đầu tiên trên WebSocket. Gateway xác minh chữ ký, audience, hạn dùng rồi consume `jti` nguyên tử. TTL đề xuất là 30 giây. Một replica dùng bộ nhớ có TTL với thời hạn vé nằm trong thời gian sống của tiến trình. Nếu yêu cầu chống replay qua restart hoặc nhiều replica, dùng kho consume nguyên tử dùng chung trước khi bật cấu hình đó.
3. Gateway giữ chỗ cho kết nối và đăng ký trạng thái `CONNECTING` có thể hủy trước khi resolve target. Nó đối chiếu generation, thời hạn, trạng thái `READY`, quyền hiện tại và giới hạn kết nối. Namespace, Pod, container và shell argv lấy từ [API nội bộ](environment-service.md#api-nội-bộ). Gateway kiểm tra Pod UID và trạng thái sẵn sàng trước khi gọi exec.
4. Gateway xử lý event cho cả `CONNECTING` và `CONNECTED`. Sau khi exec mở, kiểm tra lại quyền và trạng thái môi trường trước khi chuyển sang `CONNECTED` và truyền I/O. Khi nhận invalidation, timer hết hạn hoặc revalidation từ chối, hủy context của stream và giải phóng chỗ.

Mỗi replica nhận lifecycle event qua queue riêng. Gateway lập timer theo `expiresAt` và revalidate định kỳ với cả Environment Service lẫn Business Backend. Khi mất broker, kích hoạt revalidation ngay. Khi quá thời gian cho phép mà không xác minh được quyền hoặc trạng thái, Gateway đóng phiên. Chu kỳ revalidation và ngưỡng lỗi cần được chọn theo độ trễ thu hồi chấp nhận được.

| Trigger | Lý do đóng |
| --- | --- |
| Client ngắt | `CLIENT_DISCONNECTED` |
| Hết TTL | `ENVIRONMENT_EXPIRED` |
| Reset | `ENVIRONMENT_RESET` |
| Terminate | `ENVIRONMENT_TERMINATED` |
| Thu hồi quyền | `ACCESS_REVOKED` |
| Pod mất hoặc không còn là target hợp lệ | `TARGET_UNAVAILABLE` |
| Hết thời gian không hoạt động | `IDLE_TIMEOUT` |
| Deploy hoặc shutdown | `SERVER_SHUTDOWN` |
| Shell kết thúc | `PROCESS_EXITED` |

Gateway giới hạn buffer, áp dụng backpressure và theo dõi số phiên, thời lượng kết nối, lỗi mở kết nối, throughput, dung lượng buffer, độ trễ exec và số lần đóng cưỡng bức. Khi shutdown, đưa readiness về false, dừng nhận kết nối mới rồi drain đến hết thời hạn. Đóng WebSocket kết thúc phiên tương tác. Việc thu hồi toàn bộ tiến trình của generation dựa vào cleanup workload. Nếu cần khôi phục đúng shell qua reconnect, dùng tmux trong Pod hiện tại và xác định riêng vòng đời phiên tmux.

## Quyền Kubernetes

Hai service dùng ServiceAccount riêng. Environment Service quản lý namespace lab, Pod, NetworkPolicy, ResourceQuota và các RoleBinding cần thiết. Gateway có quyền đọc Pod và dùng `pods/exec` qua RoleBinding giới hạn trong namespace lab. Ràng buộc quyền `bind` của Environment Service vào role được duyệt và dùng admission policy để giới hạn phạm vi tạo binding và xóa namespace. Kiểm chứng chính sách với namespace lab và namespace Business Backend trước khi triển khai. Workload lab dùng danh tính riêng và được áp dụng chính sách cô lập ngay khi cấp phát. [Kubernetes RBAC](https://kubernetes.io/docs/reference/access-authn-authz/rbac/)

## Quyết định

| ADR | Quyết định |
| --- | --- |
| ADR-001 | Một K3s cluster |
| ADR-002 | Business Backend theo Layered Monolith |
| ADR-003 | Environment Service và Terminal Gateway độc lập |
| ADR-004 | Go và client-go cho service hạ tầng |
| ADR-005 | Environment Service sở hữu persistent lifecycle |
| ADR-006 | Gateway dùng trạng thái phiên trong RAM và không có database riêng trong MVP |
| ADR-007 | Terminal ticket cho WebSocket |
| ADR-008 | Mỗi lần reset tạo generation mới |
| ADR-009 | RabbitMQ chuyển lifecycle event |
| ADR-010 | Quyền Kubernetes Exec theo namespace lab |
| ADR-011 | Dùng Kubernetes Exec cho terminal |
| ADR-012 | Dùng image cache cho cấp phát |
| ADR-013 | Dùng tmux nếu cần khôi phục shell cũ |

Đặc tả triển khai đầu tiên nằm ở [Environment Service](environment-service.md).
