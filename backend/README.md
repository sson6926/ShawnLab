# ShawnLab Business Backend

Module Spring Boot chạy trên Java 17 trở lên và PostgreSQL. Flyway tạo các bảng `users`, `roles`, `user_roles` và thêm hai role `USER`, `ADMIN`. Dữ liệu nghiệp vụ tham chiếu `users.id` để giữ nguyên UUID khi chuyển cơ chế đăng nhập.

## Chạy cục bộ

Tạo database `shawnlab` và một tài khoản PostgreSQL có quyền chạy migration trong database này. Từ thư mục gốc của workspace, với Maven 3.6.3 trở lên, chạy trong PowerShell.

```powershell
$env:DB_URL = 'jdbc:postgresql://localhost:5432/shawnlab'
$env:DB_USER = 'shawnlab'
$env:DB_PASSWORD = Read-Host 'PostgreSQL password' -MaskInput
mvn -f backend/pom.xml spring-boot:run
```

API mặc định lắng nghe ở cổng 8080. Với HTTPS, đặt `SESSION_COOKIE_SECURE=true`.

Swagger UI tại `/swagger-ui.html` và OpenAPI JSON tại `/v3/api-docs`. Đặt `OPENAPI_ENABLED=false` để tắt cả hai.

## Phiên đăng nhập

Frontend gọi các API từ cùng origin, có thể dùng reverse proxy hoặc proxy của dev server cho `/api`. Giữ cookie phiên qua các request. Gọi `GET /api/v1/auth/csrf` và dùng cặp `headerName`, `token` nhận được cho các request `POST`, `PATCH` và `PUT`. Lấy token mới sau khi đăng nhập, đăng xuất hoặc đổi mật khẩu. Sau khi đổi mật khẩu, đăng nhập lại để tiếp tục. Phiên lưu trong bộ nhớ của tiến trình backend và hết hạn sau 30 phút không hoạt động.

| Method | Path | Body hoặc tham số |
|---|---|---|
| GET | `/api/v1/auth/csrf` | Lấy token CSRF |
| POST | `/api/v1/auth/register` | `username`, `email`, `password`, `displayName` |
| POST | `/api/v1/auth/login` | `username`, `password` |
| POST | `/api/v1/auth/logout` | Kết thúc phiên |
| GET | `/api/v1/users/me` | Xem hồ sơ |
| PATCH | `/api/v1/users/me` | `displayName` và/hoặc `avatarUrl`. Gửi `avatarUrl: null` để xóa ảnh |
| PUT | `/api/v1/users/me/password` | `currentPassword`, `newPassword` |
| GET | `/api/v1/admin/users` | `page` bắt đầu từ 0, `size` mặc định 20, tối đa 100 |
| GET | `/api/v1/admin/users/{id}` | Xem chi tiết |
| PATCH | `/api/v1/admin/users/{id}/status` | `status` nhận `ACTIVE`, `SUSPENDED`, `DEACTIVATED` |
| PUT | `/api/v1/admin/users/{id}/roles` | `roles` là danh sách tên role thay thế toàn bộ danh sách hiện tại |

Tên đăng nhập dài 1–50 ký tự, gồm chữ cái ASCII, chữ số, dấu chấm, gạch dưới hoặc gạch ngang. Mật khẩu mới dài 8–128 ký tự. PostgreSQL kiểm tra trùng username và email không phân biệt hoa thường.

Lỗi nghiệp vụ và phân quyền trả `application/problem+json` với trường `code`, ví dụ `USERNAME_ALREADY_IN_USE`. Frontend có thể dựa vào `code` để xử lý lỗi và dùng `detail` để hiển thị thông báo.

## Cấp quyền cho quản trị viên đầu tiên

Đăng ký tài khoản qua API. Dùng tài khoản vận hành PostgreSQL để cấp role `ADMIN` cho đúng UUID mà API đăng ký trả về.

```sql
INSERT INTO user_roles (user_id, role_id)
SELECT u.id, r.id
FROM users u
CROSS JOIN roles r
WHERE u.id = '<UUID từ API đăng ký>'::uuid
  AND r.name = 'ADMIN'
ON CONFLICT (user_id, role_id) DO NOTHING;
```

Các tài khoản mới có role `USER`. Phiên hiện tại đọc trạng thái và quyền từ database trên mỗi request.

## Tạo bài lab

Admin gọi `POST /api/v1/admin/labs` với `title`, `slug` và `difficulty`. Hai trường `description` và `thumbnailUrl` là tùy chọn. Slug dùng chữ thường ASCII và chữ số, các nhóm có thể cách nhau bằng dấu gạch ngang. Độ khó nhận `BEGINNER`, `INTERMEDIATE` hoặc `ADVANCED`.

API trả `201 Created` với `labId` và `versionId` của bản nháp số 1. Slug trùng trả `409` với mã `LAB_SLUG_EXISTS`.

Đọc bản nháp để lấy `ETag`, gửi nội dung qua `PUT /api/v1/admin/labs/{labId}/versions/{versionId}` rồi xuất bản bằng `POST /api/v1/admin/labs/{labId}/versions/{versionId}/publish`. Hai yêu cầu ghi dùng `If-Match` với `ETag` mới nhất. Xem [hợp đồng API](../docs/backend-completion-plan.md) cho cấu hình môi trường, lịch sử phiên, reset, bộ chấm và API vận hành.

Biến `LABS_RUNTIME_PROFILES` nhận một mảng JSON gồm các profile do người vận hành khai báo. Khi bỏ qua, backend cung cấp `busybox-basic` dùng runner `shawnlab-lab-runner:v1` với `FILE_TEXT_EQUALS` và `busybox-legacy` dùng BusyBox với `MVP_ANSWER_FILE`. Để bật reset và xuất bản lab dùng checker mới, làm theo [hướng dẫn K3s](../deploy/mvp/README.md#build-và-nạp-image).

Chạy kiểm thử tích hợp PostgreSQL bằng `mvn -f backend/pom.xml verify` khi Docker đang chạy.

## Demo luồng người học

Xem [hướng dẫn triển khai MVP trên K3s](../deploy/mvp/README.md) để bật cấp phát theo phiên, tạo dữ liệu bài mẫu và thử chấm bài trong Pod.
