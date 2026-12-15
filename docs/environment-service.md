# Thiết kế Environment Service

Environment Service chịu trách nhiệm cấp phát, reset và thu hồi tài nguyên lab. PostgreSQL lưu trạng thái mong muốn và lịch sử chuyển trạng thái. Kubernetes cung cấp trạng thái tài nguyên thực tế. Business Backend gửi lệnh và nhận sự kiện qua RabbitMQ. Gateway đọc trạng thái hiện tại qua API nội bộ.

## Lệnh và API nội bộ

Command envelope v1 gồm `commandId`, `type`, `schemaVersion`, `environmentId`, `sessionId` và `payload`. Business Backend tạo các ID ổn định trước khi gửi và dùng lại khi retry.

| Routing key | Payload và hiệu lực |
| --- | --- |
| `environment.provision.requested` | `labVersionId`, `spec` là snapshot cấu hình lab đã được duyệt và `ttlSeconds`. Tạo environment ở generation 1. TTL bắt đầu khi lần đầu đạt `READY`. |
| `environment.reset.requested` | `expectedGeneration`. Chỉ nhận khi generation hiện tại khớp và đang `READY`. Giữ nguyên `expiresAt`. |
| `environment.terminate.requested` | `reason`. Kết thúc toàn bộ environment, kể cả khi reset hoặc provision đang chạy. Lặp lại khi đã terminate trả cùng kết quả. |

Nếu terminate tới trước provision, lưu bản ghi `TERMINATED` theo `environmentId` để lệnh provision đến muộn không dựng tài nguyên. Reset sai generation hoặc sai trạng thái trả kết quả từ chối qua `environment.command.rejected`, kèm `commandId`, trạng thái, generation nếu có và mã lỗi. Business Backend giữ quyền quyết định nghiệp vụ và chỉ publish lệnh sau khi xác thực quyền.

| API nội bộ | Kết quả |
| --- | --- |
| `GET /internal/v1/environments/{environmentId}` | Trả snapshot gồm `environmentId`, `sessionId`, `generation`, `revision`, `status`, `expiresAt`. Backend dùng để cấp ticket và đối soát trạng thái. |
| `GET /internal/v1/environments/{environmentId}/nodes/{node}/terminal-target?generation=3` | `200` với snapshot và target hợp lệ. `400` nếu thiếu generation hoặc sai định dạng, `404` nếu không có environment hoặc node, `409` nếu generation không khớp hoặc chưa sẵn sàng, `410` nếu hết hạn hoặc đang/đã terminate, `403` nếu node tắt terminal. |

API xác thực danh tính service gọi và đọc nguồn PostgreSQL có thể thấy các transaction đã commit. `terminal-target` kiểm tra generation, `READY` và thời hạn ngay cả khi bộ quét TTL chưa chạy. Phản hồi lỗi có `code` để Gateway xác định lý do đóng và chỉ trả tọa độ Pod khi request đủ điều kiện.

```json
{
  "environmentId": "env-001",
  "sessionId": "session-001",
  "generation": 3,
  "revision": 11,
  "status": "READY",
  "expiresAt": "2026-12-15T08:30:00Z",
  "terminalEnabled": true,
  "target": {
    "namespace": "env-001-g3",
    "podName": "workstation-a7b3",
    "podUid": "550e8400-e29b-41d4-a716-446655440000",
    "containerName": "main",
    "shell": ["/bin/bash"]
  }
}
```

## Trạng thái và dữ liệu

| Trạng thái | Chuyển tiếp |
| --- | --- |
| `REQUESTED` | `PROVISIONING`, `FAILED`, `TERMINATING` |
| `PROVISIONING` | `READY`, `FAILED`, `TERMINATING` |
| `READY` | `RESETTING`, `FAILED`, `TERMINATING` |
| `RESETTING` | `PROVISIONING` ở generation mới sau cleanup, hoặc `TERMINATING` |
| `FAILED` | `TERMINATING` khi cần dọn tài nguyên hoặc kết thúc phiên |
| `TERMINATING` | `TERMINATED` sau khi xác nhận cleanup |
| `TERMINATED` | Kết thúc |

Mỗi thay đổi trạng thái cập nhật `revision` tăng dần trên cùng hàng environment. `generation` chỉ tăng sau cleanup của lần reset và trước khi tạo tài nguyên mới. Ghi deadline riêng cho provision và reset để các tác vụ chưa sẵn sàng vẫn có thể được xử lý khi vượt thời hạn.

| Bảng | Dữ liệu và ràng buộc chính |
| --- | --- |
| `environments` | PK `id`, `session_id`, `lab_version_id`, snapshot bất biến, `status`, `generation`, `revision`, `ttl_seconds`, `expires_at`, `failure_code`, timestamps. Bản ghi terminate đến sớm có thể chưa có snapshot. |
| `environment_generations` | PK `(environment_id, generation)`, namespace unique, namespace UID, trạng thái cleanup. |
| `environment_nodes` | PK `(environment_id, generation, node_name)`, Pod name, UID, container, shell argv và cờ terminal. FK tới generation. |
| `capacity_pools` | PK `pool_id`, ngân sách cấp phát CPU, memory, số Pod, số environment và storage nếu lab dùng volume. |
| `resource_reservations` | Một hàng theo `environment_id`, pool, định lượng được giữ và thời điểm giải phóng. |
| `processed_commands` | PK `command_id`, hash nội dung chuẩn hóa và kết quả xử lý. ID trùng với payload khác là lỗi. |
| `reconcile_jobs` | Một hàng theo `environment_id`, `run_after`, thời hạn lease, số lần thử và lỗi gần nhất. |
| `outbox_events` | PK `event_id`, routing key, payload, `next_attempt_at`, số lần thử, `published_at`. |

Tạo index cho environment chưa kết thúc theo `expires_at`, job theo `run_after` và outbox chưa publish theo `next_attempt_at`. Chốt retention của command và tombstone theo thời gian tối đa broker hoặc publisher có thể phát lại lệnh.

## Reservation và provisioning

1. Consumer mở transaction, chống xử lý trùng theo `commandId`, kiểm tra điều kiện chuyển trạng thái, ghi job và outbox cùng thay đổi nghiệp vụ. Chỉ ACK RabbitMQ sau commit. Job có thể retry độc lập với lần giao message.
2. Worker khóa hàng pool khi kiểm tra và giữ ngân sách để hai yêu cầu đồng thời không vượt cùng hạn mức. Dùng một thứ tự lấy khóa nhất quán cho pool và environment. Nếu thiếu chỗ, giữ `REQUESTED`, lên lịch thử lại có backoff và báo `FAILED` khi quá deadline chờ. Reset giữ reservation qua các generation. Reservation phản ánh ngân sách dành cho lab trên cluster dùng chung. Kết quả schedule thực tế vẫn do Kubernetes quyết định.
3. Tạo namespace riêng theo environment/generation và gắn nhãn owner. Cài quota, chính sách mạng và quyền namespace trước khi tạo workload. Dùng tên tài nguyên ổn định cho mỗi lần tạo có thể retry, lưu UID đã quan sát và chỉ adopt tài nguyên khớp owner và cấu hình mong muốn. Nếu cần tạo lại Pod trong cùng generation, cấp một tên có hậu tố mới. Ở MVP, một target Pod bị mất khi đang `READY` đưa environment sang `FAILED` và kích hoạt cleanup.
4. Chờ các node bắt buộc đạt readiness, lưu ánh xạ target và cập nhật `READY` trong cùng transaction với outbox. Lần đầu `READY`, tính `expires_at` bằng thời gian PostgreSQL cộng TTL. Trước khi commit generation sau reset, kiểm tra lại thời hạn và trạng thái mong muốn để tránh hồi sinh environment đã bị terminate.

## Reset, hết TTL và cleanup

Reset commit `RESETTING` và event cho generation hiện tại trước khi xóa tài nguyên. Terminate hoặc TTL commit `TERMINATING` và event tương ứng. Từ commit đó, mọi lookup mới đối với generation đang bị thu hồi đều bị từ chối. TTL vẫn áp dụng trong reset, provisioning của generation sau và cleanup. Nếu TTL thắng reset, bỏ qua bước cấp phát generation mới.

Lookup và Kubernetes Exec là hai request riêng. Một lookup hợp lệ ngay trước khi reset commit có thể dẫn đến một exec bắt đầu sau commit. Gateway đăng ký kết nối đang mở trước lookup, hủy nó khi có event, và revalidate sau exec trước khi chuyển I/O. Namespace theo generation và tên Pod không tái sử dụng cho target thay thế giúp cô lập luồng cũ. Đọc Pod UID là bước đối chiếu, vì API exec định tuyến theo tên và không có UID precondition. Nếu yêu cầu về sau là cấm tuyệt đối shell khởi chạy sau thời điểm thu hồi, cần cơ chế cưỡng chế tại nơi khởi chạy shell. [Kubernetes Pod API](https://kubernetes.io/docs/reference/kubernetes-api/core/pod-v1/)

Cleanup xóa namespace lab theo tên và UID đã ghi nhận, sau đó đợi Kubernetes xác nhận namespace đã biến mất. Nếu namespace chưa được tạo, xác minh theo tên đã dự trù cùng thông tin owner trước khi kết luận. Xác nhận tài nguyên ngoài namespace, nếu có, đã được dọn theo chính sách của chúng. Sau cleanup, reset tăng generation và lên lịch provision. Terminate giải phóng reservation và phát `environment.terminated` cùng transaction với `TERMINATED`. Namespace mắc finalizer giữ nguyên trạng thái cleanup, backoff và phát cảnh báo vận hành.

## Reconciliation và message delivery

MVP dùng PostgreSQL advisory lock theo phiên DB để mỗi database chỉ có một reconciler thao tác Kubernetes tại một thời điểm. Kubernetes call chạy ngoài transaction. Trước khi ghi kết quả, worker khóa hàng environment và đối chiếu revision đã đọc. Khi cần xử lý nhiều job song song, có thể chuyển sang claim từng job bằng lease bền vững và `FOR UPDATE SKIP LOCKED`. Retry dùng lại định danh tài nguyên. Vì Kubernetes call đã gửi có thể hoàn tất sau khi mất kết nối DB hoặc terminate bắt đầu, worker định kỳ tìm namespace còn sót theo owner và các generation đã dọn. Worker ưu tiên đưa các hàng đến hạn TTL trở lại danh sách cần xử lý theo giờ PostgreSQL. [PostgreSQL SELECT](https://www.postgresql.org/docs/18/sql-select.html)

Outbox relay dùng publisher confirm, retry khi không chắc kết quả và giữ nguyên `eventId` khi publish lại. Với queue bắt buộc nhận, kiểm tra routing và xử lý trường hợp message bị trả về. Consumer chấp nhận giao trùng. Backend áp dụng snapshot với revision mới nhất. Gateway có queue riêng mỗi replica, dùng event làm tín hiệu hủy nhanh và API đọc trạng thái hiện tại khi cần kiểm tra lại. [RabbitMQ confirms and acknowledgements](https://www.rabbitmq.com/docs/confirms)

Lifecycle event v1 gồm `eventId`, `eventType`, `eventVersion`, `environmentId`, `generation`, `revision`, `occurredAt` và `data`. Payload mang trạng thái kết quả, `expiresAt` khi có, cùng `reason` hoặc `commandId` nếu liên quan. Các event cho cùng một thay đổi có thể chia sẻ revision và phải có `eventId` riêng.

```json
{
  "eventId": "event-001",
  "eventType": "environment.resetting",
  "eventVersion": 1,
  "environmentId": "env-001",
  "generation": 3,
  "revision": 12,
  "occurredAt": "2026-12-15T08:00:00Z",
  "data": {
    "status": "RESETTING",
    "expiresAt": "2026-12-15T08:30:00Z",
    "reason": "USER_REQUESTED_RESET",
    "commandId": "command-001"
  }
}
```

| Event | Gateway |
| --- | --- |
| `environment.ready` | Không mở shell tự động. Nếu có kết nối generation cũ, hủy chúng. |
| `environment.resetting`, `environment.failed` | Đóng kết nối đang mở hoặc đã kết nối của đúng generation bị ảnh hưởng. |
| `environment.expired`, `environment.terminating`, `environment.terminated` | Đóng kết nối của environment và dọn registry. |
| `environment.expiration.updated` | Dành cho tính năng đổi TTL. Áp dụng deadline mới với đúng generation và revision mới hơn. |

Đối với mỗi kết nối, Gateway giữ revision của snapshot gần nhất. Deadline đến muộn không ghi đè deadline mới hơn. Invalidation của generation cũ vẫn đóng kết nối thuộc generation đó dù event `ready` generation mới đến trước. Nếu `expired` và `terminating` dùng chung revision, đưa lý do hết hạn vào cả hai để chọn cùng close reason.

## Kiểm chứng trước khi triển khai

| Tình huống | Điều kiện đạt |
| --- | --- |
| Lệnh giao trùng hoặc worker chết sau khi tạo namespace | Retry dùng đúng tài nguyên, một reservation và một kết quả nghiệp vụ. |
| Hai yêu cầu đồng thời tranh phần capacity cuối | Chỉ một yêu cầu giữ được phần ngân sách còn lại. |
| Reset trong lúc mở shell | Lookup sau commit bị chặn. Kết nối đang mở nhận invalidation hoặc bị chặn khi revalidate, và không chuyển sang generation mới. |
| Terminate đến trước provision, hoặc TTL hết giữa reset | Environment không trở lại `READY`. Tài nguyên được dọn và reservation được trả. |
| Event trùng, đảo thứ tự hoặc broker mất kết nối | Luồng cũ dừng theo invalidation, timer hoặc revalidation. Luồng generation mới không bị event reset cũ đóng nhầm. |
| Namespace còn finalizer hoặc Pod bị thay | Cleanup tiếp tục được theo dõi. Gateway từ chối Pod sai UID. |
| Quyền bị thu hồi sau khi kết nối | Gateway đóng phiên trong giới hạn độ trễ revalidation đã chọn. |

Theo dõi queue depth, tuổi job chờ lâu nhất, thời gian provision và cleanup, số environment active, reservation đang giữ, lỗi reconcile và độ trễ outbox. Benchmark để chốt revalidation, idle timeout, drain timeout và deadline cấp phát trên K3s.
