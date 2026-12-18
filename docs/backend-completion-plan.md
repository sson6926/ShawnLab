# Kế hoạch hoàn thiện backend ShawnLab

## 1. Mục tiêu và phạm vi

Quản trị viên tạo, soạn và xuất bản một bài lab qua API. Người học mở bài từ thư viện, hoàn thành bài trong terminal, nhận kết quả theo từng kiểm tra, reset môi trường khi cần và xem lại lịch sử. Quản trị viên tra cứu và kết thúc các phiên cần can thiệp.

Business Backend hiện dùng Spring Boot, PostgreSQL và Flyway. Environment Service quản lý môi trường K3s qua RabbitMQ. Terminal Gateway cấp kết nối WebSocket dựa trên ticket và có bộ chấm `MVP_ANSWER_FILE` cho bài mẫu. Hệ thống đã có bảng lab, phiên bản, bước hướng dẫn, bộ chấm, phiên và bài nộp, cùng outbox gửi lệnh cấp phát. [Kiến trúc hiện tại](architecture.md) · [Hợp đồng Environment Service](environment-service.md) · [API backend hiện tại](../backend/README.md)

Phạm vi bản này gồm API quản trị nội dung lab, reset và lịch sử phiên, chấm bài theo cấu hình, và API vận hành phiên. Các API đăng nhập, hồ sơ, người dùng, thư viện, bắt đầu và kết thúc phiên, ticket terminal và quyền terminal tiếp tục hỗ trợ client hiện tại. Việc tích hợp màn hình frontend và triển khai production có thể thực hiện sau khi từng nhóm API đạt nghiệm thu.

## 2. Quy ước API

- Các endpoint trong tài liệu dùng tiền tố `/api/v1`, trừ endpoint ghi rõ là nội bộ. `/admin/**` yêu cầu `ADMIN`. Các endpoint phiên và bài nộp của người học đối chiếu chủ phiên và quan hệ giữa phiên với bài nộp. ID không tồn tại, thuộc tài khoản khác hoặc sai quan hệ cha–con trả `404`.
- Dùng cookie phiên và luồng CSRF hiện tại. Giữ `401` cho phiên đăng nhập thiếu hoặc hết hạn và `403` cho thiếu quyền hoặc CSRF không hợp lệ.
- Danh sách dùng `PageResponse<T>` với các trường `content`, `page`, `size`, `totalElements`, `totalPages`. `page` bắt đầu từ `0`, mặc định `0`. `size` mặc định `20`, trong khoảng `1–100`. Bộ lọc sai định dạng hoặc enum trả `400`.
- ID lab, version, user và submission là UUID. `sessionId` giữ kiểu chuỗi như API hiện tại. Timestamp dùng ISO 8601 UTC. Với API mới, trường tùy chọn có thể trả `null` theo hợp đồng của từng response.
- Lỗi dùng `application/problem+json` với `status`, `detail`, `code`. Các lỗi theo trường có thêm `errors[]` gồm `path`, `code`, `message`. JSON hoặc kiểu dữ liệu sai trả `400`, nội dung bản nháp không đủ điều kiện xuất bản trả `422`, xung đột nghiệp vụ trả `409`.
- API chỉnh sửa hoặc xuất bản bản nháp dùng `ETag` mạnh, ví dụ `"7"`, lấy từ revision của version. Revision tăng sau khi lưu nội dung hoặc chuyển trạng thái. `If-Match` thiếu trả `428`, khác revision hiện tại trả `412`, sai định dạng trả `400`. `GET`, `POST` tạo version và `PUT` bản nháp trả `ETag` theo revision được đọc hoặc vừa ghi.

Response mẫu khi bản nháp chưa đủ điều kiện xuất bản.

```json
{
  "type": "about:blank",
  "title": "Unprocessable Content",
  "status": 422,
  "detail": "Bản nháp chưa đủ điều kiện xuất bản.",
  "code": "LAB_PUBLISH_INVALID",
  "errors": [
    { "path": "environment.nodes[0].profile", "code": "UNKNOWN_PROFILE", "message": "Profile không khả dụng." }
  ]
}
```

## 3. Đợt 1 — Soạn và xuất bản lab

### API quản trị

| Method và đường dẫn | Đầu vào | Kết quả |
| --- | --- | --- |
| `POST /admin/labs` | `title`, `slug`, `difficulty`, `description?`, `thumbnailUrl?` | API hiện có. `201 { labId, versionId }` với bản nháp số 1. Slug trùng trả `409 LAB_SLUG_EXISTS`. |
| `GET /admin/labs` | `page`, `size`, `q?`, `status?`, `difficulty?` | `200 PageResponse<AdminLab>`. `q` tìm chuỗi con theo tên hoặc slug, không phân biệt hoa thường. Sắp theo `updatedAt DESC, id ASC`. |
| `GET /admin/labs/{labId}` | — | `200 AdminLab`. |
| `PATCH /admin/labs/{labId}` | `title?`, `slug?`, `difficulty?`, `description?`, `thumbnailUrl?` | `200 AdminLab`. Trường bỏ qua giữ giá trị cũ. `null` xóa mô tả hoặc ảnh. Chỉ đổi slug trước lần xuất bản đầu tiên. |
| `GET /admin/labs/{labId}/versions` | `page`, `size` | `200 PageResponse<VersionSummary>`. Sort `versionNumber DESC`. |
| `GET /admin/labs/{labId}/versions/{versionId}` | — | `200 VersionDetail` và `ETag`. Quản trị viên đọc được cả phiên bản đã lưu trữ. |
| `POST /admin/labs/{labId}/versions` | `{ "sourceVersionId": "uuid" }` | `201 VersionDetail`, `Location` trỏ đến version vừa tạo và `ETag`. Nguồn là một version `PUBLISHED` hoặc `ARCHIVED` của cùng lab. |
| `PUT /admin/labs/{labId}/versions/{versionId}` | `DraftContent` và `If-Match` | `200 VersionDetail` và `ETag` mới. Thay toàn bộ nội dung có thể chỉnh sửa. |
| `POST /admin/labs/{labId}/versions/{versionId}/publish` | `If-Match` | `200 VersionDetail` có `status: PUBLISHED` và `publishedAt`. |
| `POST /admin/labs/{labId}/archive` | — | `204`. Gỡ lab khỏi thư viện. Gọi lại trả `204`. |
| `GET /admin/lab-runtime-profiles` | — | `200 { items: [{ key, label, minCpuMillicores, maxCpuMillicores, minMemoryMiB, maxMemoryMiB, supportsTerminal, checkerTypes }] }`. Dùng dữ liệu này để điền lựa chọn cấu hình lab. |

`AdminLab` gồm `id`, `slug`, `title`, `description`, `thumbnailUrl`, `difficulty`, `status`, `draftVersionId`, `publishedVersionId`, `createdAt`, `updatedAt`. `VersionSummary` gồm `id`, `labId`, `versionNumber`, `status`, `createdAt`, `updatedAt`, `publishedAt`. `VersionDetail` thêm trường `content` chứa `DraftContent`. Các trạng thái lab và version dùng enum `DRAFT`, `PUBLISHED`, `ARCHIVED` đã có.

### Nội dung bản nháp

```json
{
  "introduction": "Tạo tệp đáp án trong terminal.",
  "durationSeconds": 1800,
  "environment": {
    "nodes": [
      {
        "name": "workstation",
        "profile": "busybox-basic",
        "cpuMillicores": 100,
        "memoryMiB": 64,
        "terminalEnabled": true
      }
    ]
  },
  "steps": [
    {
      "key": "create-answer",
      "title": "Tạo tệp đáp án",
      "instruction": "Tạo tệp answer.txt trong thư mục bài tập.",
      "hint": "Lưu đúng tên tệp.",
      "checks": [
        {
          "name": "Kiểm tra nội dung tệp",
          "type": "FILE_TEXT_EQUALS",
          "configuration": {
            "node": "workstation",
            "relativePath": "answer.txt",
            "expectedText": "hello-shawnlab"
          },
          "failureMessage": "Kiểm tra lại vị trí và nội dung tệp."
        }
      ]
    }
  ]
}
```

- Khi lưu dở, `introduction`, `durationSeconds` và `environment` có thể là `null`. `steps` và `checks` là mảng, dùng `[]` khi còn trống. Mỗi bước đã gửi phải có `key`, `title`, `instruction` hợp lệ. Mỗi bộ chấm đã gửi phải có đủ trường của loại tương ứng. Thứ tự mảng sinh `position` bắt đầu từ `1`.
- Khi xuất bản, yêu cầu thời lượng `1–86400` giây, ít nhất một bước, ít nhất một bộ chấm và ít nhất một node bật terminal. Giới hạn V1 gồm tối đa 32 node, 50 bước và 10 bộ chấm tổng cộng. Tên node theo regex của Environment Service, khóa bước tối đa 100 ký tự và duy nhất trong version, tên bước và tên kiểm tra tối đa 255 ký tự. Cấu hình sau khi biên dịch phải vừa giới hạn kích thước lệnh hiện hành của Environment Service.
- Runtime profile do người vận hành cấu hình. Mỗi profile ánh xạ đến image đã duyệt, tham số khởi động, shell, khoảng CPU và RAM, thư mục bài tập và loại bộ chấm hỗ trợ. API quản trị nhận `profile` cùng tài nguyên nằm trong giới hạn. Business Backend lưu cấu hình authoring và sinh `environment_spec` tương thích Environment Service khi xuất bản. Từ thời điểm đó, việc thay đổi profile chỉ ảnh hưởng lần xuất bản sau.
- Dữ liệu phiên bản cũ có thể chưa có cấu hình authoring. Admin đọc được nội dung và thông tin tài nguyên đang dùng. Khi sao chép, tự điền `profile` nếu ánh xạ khớp duy nhất với cấu hình server. Nếu chưa khớp, để profile trống trong bản nháp và yêu cầu chọn trước khi xuất bản. Bản đã xuất bản từ seed vẫn được cấp phát theo `environment_spec` đã lưu.

### Quy tắc vòng đời và ghi đồng thời

- Mỗi lab có tối đa một draft và một published version theo unique index hiện tại. Khóa hàng lab khi tạo version, xuất bản hoặc lưu trữ. Khi soạn bản nháp, khóa theo cùng thứ tự lab rồi version và kiểm tra revision sau khi lấy khóa.
- Xuất bản trong một transaction. Kiểm tra và biên dịch bản nháp, chuyển version `PUBLISHED` cũ sang `ARCHIVED`, đặt bản nháp thành `PUBLISHED`, cập nhật trạng thái lab và ghi audit. Dữ liệu bước, bộ chấm và môi trường của version đã xuất bản được giữ nguyên khi version được lưu trữ. Muốn dùng lại version cũ thì sao chép qua `POST /versions` và xuất bản bản sao.
- Khi lưu trữ lab, chuyển lab và các version `DRAFT` hoặc `PUBLISHED` của nó sang `ARCHIVED`. Thư viện và phiên mới chỉ dùng lab cùng version `PUBLISHED`. Giữ phiên, bài nộp và dữ liệu version để hiển thị lịch sử. API tạo phiên khóa hàng lab khi chọn version để không tạo phiên mới từ lab đã lưu trữ trong một cập nhật đồng thời.
- Dùng `409 DRAFT_ALREADY_EXISTS`, `409 LAB_ARCHIVED`, `409 VERSION_NOT_DRAFT` và `409 LAB_SLUG_LOCKED` cho các xung đột tương ứng. `412` được ưu tiên khi `If-Match` đã cũ sau khi xác định đúng lab và version.

## 4. Đợt 2 — Phiên, reset, lịch sử và chấm bài

### API người học

| Method và đường dẫn | Đầu vào | Kết quả |
| --- | --- | --- |
| `GET /lab-sessions/{sessionId}/lab` | — | `200` gồm `versionId`, `versionNumber`, `lab`, `introduction`, `durationSeconds`, `steps[]`, `terminalNodes[]`. Nội dung hướng dẫn lấy theo `lab_version_id` của phiên. Metadata tên, slug, mô tả và độ khó dùng thông tin hiện hành của lab. |
| `GET /lab-sessions` | `page`, `size`, `status?`, `slug?` | `200 PageResponse<SessionHistoryItem>`. Chỉ phiên học của người hiện tại, sort `createdAt DESC NULLS LAST, id DESC`. |
| `POST /lab-sessions/{sessionId}/reset` | `{ "expectedGeneration": 1 }` | `202 { sessionId, commandId, generation, status: "RESETTING", expiresAt }`. `generation` trong response là generation đang được reset. Dùng API chi tiết phiên để theo dõi kết quả. |
| `GET /lab-sessions/{sessionId}/submissions` | `page`, `size` | `200 PageResponse<SubmissionResult>`. Sort `createdAt DESC, id DESC`. |
| `GET /lab-sessions/{sessionId}/submissions/{submissionId}` | — | `200 SubmissionResult`. Thêm trường kết quả chi tiết vào response hiện có. |

`SessionHistoryItem` gồm `id`, `slug`, `title`, `versionNumber`, `status`, `generation`, `createdAt`, `endedAt`, `latestSubmissionStatus`. `SubmissionResult` giữ `id`, `status`, `generation`, `createdAt` và thêm `completedAt`, `failureCode`, `checks[]`. Mỗi check trả `stepKey`, `name`, `status`, `message`. `checks` rỗng với bài đang chấm hoặc bản ghi cũ chưa có chi tiết. `terminalNodes` là mảng tên các node bật terminal trong cấu hình đã xuất bản của phiên. Các endpoint người học giữ dữ liệu cấu hình bộ chấm và nội dung kỳ vọng ở phía server.

```json
{
  "id": "5d55ef01-47e7-44d4-9900-23c97282662e",
  "status": "FAILED",
  "generation": 2,
  "createdAt": "2026-12-18T08:00:00Z",
  "completedAt": "2026-12-18T08:00:03Z",
  "failureCode": null,
  "checks": [
    {
      "stepKey": "create-answer",
      "name": "Kiểm tra nội dung tệp",
      "status": "FAILED",
      "message": "Kiểm tra lại vị trí và nội dung tệp."
    }
  ]
}
```

### Reset và đồng bộ trạng thái

1. Trong một transaction, khóa hàng phiên, xác thực chính chủ, xác nhận trạng thái `READY`, chưa hết hạn, đúng generation và không có bài nộp `PENDING`. Ghi cờ reset đang chờ cùng `commandId`, generation kỳ vọng và outbox `environment.reset.requested`. Lần gọi lại cùng generation khi reset đang xử lý trả lại command đó. Các điều kiện bị từ chối trả `409` với mã `SESSION_NOT_READY`, `SESSION_EXPIRED`, `GENERATION_MISMATCH` hoặc `SUBMISSION_PENDING`.
2. API đọc phiên hiển thị `RESETTING` trong khi lệnh đang chờ, giữ revision của snapshot Environment Service độc lập với cờ reset. Từ lúc nhận reset, chặn tạo, tiêu thụ ticket cũ và nộp bài. Gateway đóng terminal generation cũ khi nhận sự kiện vòng đời hoặc lần kiểm tra quyền tiếp theo.
3. Đối chiếu `commandId` trong sự kiện `environment.resetting` hoặc `environment.command.rejected`. Business Backend hiện bỏ qua event từ chối, cần xử lý để dọn cờ và trả mã qua trường mới `resetFailureCode` trên API chi tiết phiên. `resetFailureCode` được xóa khi chấp nhận yêu cầu reset mới. Giữ quy tắc revision tăng dần cho trạng thái môi trường, đồng thời xử lý kết quả command một cách idempotent ngay cả khi event đến sau snapshot cùng revision.
4. Khi môi trường `READY` ở generation mới, mở lại quyền cấp ticket và nộp bài. Giữ `expiresAt` của phiên. `FAILED`, `TERMINATING` và `TERMINATED` kết thúc yêu cầu reset đang theo dõi. Lệnh kết thúc được phép khi đang reset và trạng thái kết thúc chiếm ưu tiên trước event reset đến muộn.
5. Khi command đã publish quá 30 giây mà chưa có kết quả, reconciler đọc snapshot và tra kết quả xử lý qua `GET /internal/v1/environments/{environmentId}/commands/{commandId}`. Đây là endpoint mới chỉ cho Business Backend, trả `200 { commandId, outcome, reason, processedAt }` với `outcome` là `ACCEPTED` hoặc `REJECTED`, và `404` khi chưa xử lý hoặc lệnh thuộc môi trường khác. Gắn `environment_id` với các dòng `processed_commands` mới để đối chiếu. Giữ cờ reset khi lệnh có thể còn đang chờ broker, phát cảnh báo vận hành sau 120 giây và cho phép kết thúc phiên. Reconciler chạy theo lô mỗi 10 giây.

### Chấm theo cấu hình

- Giữ nhánh `MVP_ANSWER_FILE` đang chạy cho bài mẫu cũ. Bộ chấm mới dùng `FILE_TEXT_EQUALS`. Chỉ dùng `node` thuộc phiên và profile có hỗ trợ checker. `relativePath` là đường dẫn tương đối trong thư mục bài tập, tối đa 240 ký tự, loại bỏ đường dẫn tuyệt đối, thành phần `..` và ký tự xuống dòng hoặc NUL. `expectedText` là UTF-8, tối đa 4 KiB.
- Gateway bổ sung endpoint nội bộ `POST /internal/v1/validation/file-text-equals` nhận `{ sessionId, environmentId, generation, node, workspace, relativePath, expectedText }`. `workspace` lấy từ profile khi xuất bản. Giữ cơ chế xác thực dịch vụ hiện tại. Trả `200 { passed }`, `409` nếu môi trường hoặc generation đã đổi và `503` nếu không thực hiện được phép đọc. Kiểm tra mục tiêu trước và sau phép đọc. Dùng trình đọc cố định trong profile, kiểm tra đường dẫn nằm trong thư mục bài tập và chỉ đọc tệp thường. So sánh UTF-8 chính xác sau khi bỏ tối đa một ký tự LF cuối ở phía tệp. Giới hạn đọc 4 KiB, thời gian tối đa 3 giây mỗi kiểm tra.
- Worker lấy danh sách kiểm tra theo thứ tự bước và vị trí trong version đã gắn với phiên. `FAILED` khi thiếu tệp, tệp vượt giới hạn hoặc nội dung sai. `ERROR` khi timeout, lỗi dịch vụ hoặc môi trường đổi trạng thái giữa lúc chấm. Kết quả chung là `ERROR` nếu có lỗi hệ thống, `FAILED` nếu có kiểm tra không đạt, và `PASSED` khi tất cả đạt.
- Tiếp tục dùng một bài `PENDING` cho mỗi phiên. Gọi nộp lại khi đang chấm trả bài đang xử lý. Lấy job bằng khóa hiện tại và dùng lease 60 giây cho lượt chấm tối đa 40 giây. Ghi chi tiết và trạng thái chung cùng transaction, có điều kiện `attemptId`, generation và trạng thái phiên. Nếu worker mất lease hoặc phiên đã kết thúc, kết quả đến muộn không ghi đè kết quả hợp lệ.

## 5. Đợt 3 — API vận hành phiên

| Method và đường dẫn | Đầu vào | Kết quả |
| --- | --- | --- |
| `GET /admin/lab-sessions` | `page`, `size`, `status?`, `labId?`, `userId?` | `200 PageResponse<AdminSession>`, dùng cùng thứ tự với lịch sử phiên. |
| `GET /admin/lab-sessions/{sessionId}` | — | `200 AdminSession` gồm dữ liệu lịch sử, `userId`, `labId`, `versionId`, `environmentId`, `revision`, `expiresAt`, `failureCode`, `resetFailureCode` và ID lệnh pending nếu có. |
| `GET /admin/lab-sessions/metrics` | — | `200` với số và tuổi lệnh chưa publish, reset quá hạn, bài nộp đang chờ, thời gian cấp phát và dọn dẹp trung bình, số kết quả chấm và số lỗi chấm trong 24 giờ. |
| `DELETE /admin/lab-sessions/{sessionId}` | — | `202 AdminSession`. Thu hồi quyền terminal và đưa phiên vào cleanup theo luồng hiện có, ghi lý do `ADMIN_REQUESTED_TERMINATION`. Gọi lại khi đang dọn hoặc đã dọn trả trạng thái hiện tại. |

Các API vận hành trên chỉ xử lý phiên học có `lab_version_id`. Luồng cấp và thu hồi terminal thủ công tiếp tục dùng `/admin/lab-sessions/{sessionId}/terminal-access`. Ghi audit thành công cho xuất bản, lưu trữ và quản trị viên kết thúc phiên, gồm `actorUserId`, `action`, `targetId`, `occurredAt` và `requestId` nếu có.

Theo dõi số và tuổi của lệnh chưa publish, số reset quá 120 giây, tuổi bài nộp `PENDING`, thời gian provision và cleanup, tỉ lệ `ERROR` khi chấm. Log theo `sessionId`, `environmentId`, `commandId`, `submissionId` và `generation`; log giữ metadata kỹ thuật và mã lỗi.

## 6. Migration, triển khai và tương thích

1. **Đợt 1.** Thêm migration Flyway cho `lab_versions.edit_revision`, cấu hình authoring và audit. Khởi tạo revision cho version cũ, để cấu hình authoring cũ trống. Dùng index giới hạn số draft và published version hiện tại. Bật API quản trị authoring sau khi test publish và xác nhận bài seed còn đọc được.
2. **Đợt 2.** Thêm các trường `created_at`, `ended_at`, cờ reset, kết quả chấm theo check và thời điểm hoàn thành. Dữ liệu mới ghi đúng timestamp ngay khi tạo và khi chuyển `TERMINATED`. Với phiên cũ, chỉ backfill khi có timestamp gốc đáng tin. Các phiên còn lại trả `null`. Triển khai thay đổi tương thích ở Environment Service và Gateway trước, triển khai Business Backend sau rồi bật reset và checker mới. Dùng các flag riêng cho hai tính năng mới để có thể tắt tiếp nhận yêu cầu mới trong khi worker xử lý hết tác vụ đã nhận.
3. **Đợt 3.** Bổ sung API vận hành và metric. Đồng bộ OpenAPI, tài liệu triển khai K3s và ví dụ request với mã thực tế. Kiểm tra ứng dụng frontend hiện tại vẫn dùng được các response cũ trước khi chuyển sang các API mới.

Rollback ứng dụng bằng image đã biết ổn định. Giữ migration bổ sung và giữ dữ liệu đã ghi. Nếu một bài dùng checker mới đã xuất bản, điều phối rollback với việc ngừng tiếp nhận phiên mới của bài đó hoặc giữ worker tương thích cho đến khi các phiên hiện tại kết thúc.

## 7. Kiểm thử và nghiệm thu

| Nhóm | Kịch bản bắt buộc |
| --- | --- |
| Phân quyền | `USER` vào `/admin/**` nhận `403`. Truy cập phiên hoặc bài nộp của người khác nhận `404`. Client cũ dùng cookie và CSRF như trước. |
| Authoring | Tạo bản nháp, lưu dở, lỗi publish chỉ rõ trường, clone version, lọc và phân trang. Hai admin cùng ghi một `ETag` thì chỉ một ghi thành công. Hai yêu cầu xuất bản đồng thời giữ tối đa một version `PUBLISHED`. |
| Vòng đời phiên bản | Mở phiên v1 rồi xuất bản v2. Phiên v1 vẫn đọc hướng dẫn và chấm theo v1. Phiên mới dùng v2. Archive gỡ lab khỏi catalog và phiên v1 vẫn kết thúc được. |
| Reset | Gửi hai lần cùng generation chỉ sinh một lệnh. Gửi khi đang chấm, sai generation hoặc hết hạn nhận `409`. Event trùng, đến muộn hoặc bị mất được xử lý đúng qua đối soát. Finish trong lúc reset vẫn dọn được môi trường. |
| Chấm và lịch sử | Nội dung đúng, sai, thiếu tệp, vượt giới hạn, timeout và target đổi generation. Bài nộp đồng thời trả cùng lượt đang chấm. Bài cũ thiếu chi tiết vẫn đọc được. Lịch sử truy xuất đúng người dùng và đúng thứ tự. |
| End-to-end trên K3s | Tạo một lab mới hoàn toàn qua API quản trị, xuất bản, đăng nhập bằng người học, bắt đầu lab, mở terminal, nhận kết quả Chưa đạt rồi Đạt, reset, kết nối vào generation mới, kết thúc và xác nhận tài nguyên được dọn. Chạy lại luồng bài mẫu hiện tại để kiểm tra tương thích. |

Chạy `mvn -f backend/pom.xml verify` với PostgreSQL dùng cho kiểm thử tích hợp. Chạy `go test ./...` trong `environment-service` và `terminal-gateway`. Mỗi đợt được nghiệm thu khi nhóm API tương ứng có hợp đồng OpenAPI, kiểm thử tích hợp và bằng chứng chạy với phiên bản các dịch vụ sẽ triển khai.
