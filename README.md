# Grand Hotel & Resorts - Backend API

Dịch vụ backend quản lý khách sạn, đặt phòng và phân quyền RBAC được xây dựng bằng **Java 21**, **Spring Boot 4.1.2**, **Spring Security** (JWT HMAC-SHA384) và **MongoDB**.

## Tính năng chính

- **Xác thực và phân quyền (RBAC):** Đăng ký tài khoản mặc định `ROLE_USER`, đăng nhập JWT stateless, mã hóa mật khẩu bằng BCrypt, kiểm soát quyền theo `@PreAuthorize`, quản lý ma trận quyền hạn cho các vai trò (`ROLE_SYSADMIN`, `ROLE_ADMIN`, `ROLE_MANAGER`, `ROLE_RECEPTIONIST`, `ROLE_CASHIER`, `ROLE_HOUSEKEEPING`, `ROLE_USER`).
- **Đặt phòng và kiểm soát tồn kho:** Quản lý đặt phòng theo khoảng ngày với khóa từng đêm (`room_night_locks`), xử lý theo Saga (tạo đơn, giữ chỗ VietQR, xác nhận thanh toán, đổi phòng, hủy và bù trừ tự động).
- **Chống lạm dụng giữ chỗ và hàng đợi ưu tiên:** Điểm tin cậy (`TrustScoreService`), giới hạn số đêm giữ chỗ đồng thời, circuit breaker theo tỷ lệ giữ phòng, danh sách chờ ưu tiên (`WaitlistService`), tích hợp Cloudflare Turnstile tùy chọn và thông báo realtime qua SSE.
- **Tài chính và báo cáo:** Thống kê doanh thu phòng, dịch vụ, tiền cọc, công suất phòng theo tháng/năm và phân trang giao dịch qua MongoDB Aggregation Pipeline.

## Kiến trúc module

Các package chính dưới `src/main/java/com/hotel/backend`:

| Package | Vai trò |
|---|---|
| `config` | Cấu hình bảo mật, JWT, CORS, rate limit, index MongoDB, khởi tạo role và tài khoản SysAdmin, xử lý lỗi tập trung |
| `controllers` | REST controllers (`AuthController`, `AdminController`, `PublicApiController`) |
| `services` | Nghiệp vụ xác thực, quản trị, tình trạng phòng, tài chính, audit log, điểm tin cậy, Turnstile, circuit breaker, waitlist, SSE |
| `services/saga` | Điều phối đặt phòng Saga, khóa đêm phòng, thanh toán, hàng đợi ưu tiên và scheduler thu hồi giữ chỗ hết hạn |
| `models` | Tài liệu MongoDB (`Room`, `Booking`, `Transaction`, `User`, `Role`, `BookingSaga`, `RoomNightLock`, `HoldAttempt`, `WaitlistEntry`, `AuditLog`) |
| `repositories` | Spring Data MongoDB repositories |
| `dto` | Request/response DTOs |
| `exception` | Ngoại lệ nghiệp vụ (`BookingConflictException`) |

## Các nhóm API chính

### Xác thực (`/api/auth`)
- `POST /api/auth/login` - Đăng nhập và cấp JWT token
- `POST /api/auth/register` - Đăng ký tài khoản khách hàng (`ROLE_USER`)
- `POST /api/auth/logout` - Đăng xuất
- `GET /api/auth/me` - Lấy thông tin tài khoản hiện tại
- `PUT /api/auth/profile` - Cập nhật hồ sơ cá nhân

### Quản trị (`/api/admin`)
- `GET /api/admin/users` - Danh sách người dùng
- `PATCH /api/admin/users/{userId}/toggle-status` - Khóa/mở khóa tài khoản
- `GET /api/admin/roles` - Danh sách vai trò
- `POST /api/admin/roles/grant-to-user/{userId}` - Gán vai trò cho người dùng
- `PUT /api/admin/roles/{roleId}/permissions` - Cập nhật ma trận quyền cho vai trò

### Nghiệp vụ khách sạn (`/api/public`)
- **Phòng:** `GET /api/public/rooms`, `GET /api/public/rooms/availability`, `GET /api/public/rooms/{id}/calendar`, `POST /api/public/rooms`, `PATCH /api/public/rooms/{id}/cleaning-status`, `DELETE /api/public/rooms/{id}`
- **Đặt phòng:** `GET /api/public/bookings`, `POST /api/public/bookings`, `POST /api/public/bookings/{id}/confirm-payment`, `PUT /api/public/bookings/{id}/status`, `PUT /api/public/bookings/{id}/change-room`, `DELETE /api/public/bookings/{id}`
- **Giao dịch & báo cáo:** `GET /api/public/transactions`, `GET /api/public/transactions/summary`, `GET /api/public/transactions/paged`, `POST /api/public/transactions`, `PUT /api/public/transactions/{id}/confirm`
- **Vai trò & nhân sự:** `GET /api/public/roles`, `PUT /api/public/roles/{id}`, `DELETE /api/public/roles/{id}`, `GET /api/public/staff`, `POST /api/public/staff`, `PATCH /api/public/staff/{id}/toggle-status`, `DELETE /api/public/staff/{id}`
- **Danh sách chờ & vận hành:** `POST /api/public/waitlist`, `GET /api/public/waitlist/me`, `DELETE /api/public/waitlist/{id}`, `GET /api/public/sagas`, `GET /api/public/audit-logs`, `GET /api/public/circuit-breaker/status`, `GET /api/public/notifications/stream`

## Tài khoản SysAdmin mặc định

Tài khoản SysAdmin được `DataInitializer` tự động tạo ở lần khởi động đầu tiên dựa trên các biến `SYSADMIN_*` trong `.env`.

- Không hardcode mật khẩu trong mã nguồn và không commit file `.env`.
- Nên cấu hình `SYSADMIN_PASSWORD` đủ mạnh (tối thiểu 8 ký tự, gồm chữ hoa, chữ thường, số và ký tự đặc biệt).
- Nếu để trống `SYSADMIN_PASSWORD` khi khởi tạo lần đầu, hệ thống sẽ sinh mật khẩu ngẫu nhiên (UUID) và ghi cảnh báo trong log.
- Khi tài khoản đã tồn tại trong MongoDB, việc sửa `SYSADMIN_PASSWORD` trong `.env` sẽ không tự ghi đè mật khẩu cũ.

## Biến môi trường

Sao chép `.env.example` thành `.env` và điền các giá trị phù hợp:

| Biến | Mặc định | Bắt buộc | Mô tả |
|---|---|---|---|
| `SERVER_PORT` | `2402` | Không | Cổng HTTP của backend |
| `MONGODB_URI` | - | Có | Chuỗi kết nối MongoDB (local hoặc Atlas; xem định dạng placeholder trong `.env.example`) |
| `JWT_SECRET` | - | Có | Khóa bí mật JWT mã hóa Base64 (tối thiểu 256-bit) |
| `JWT_EXPIRATION_MS` | `86400000` | Không | Thời gian hết hạn JWT (mili-giây, mặc định 24 giờ) |
| `SYSADMIN_USERNAME` | `sysadmin` | Không | Tên đăng nhập tài khoản SysAdmin khởi tạo lần đầu |
| `SYSADMIN_EMAIL` | `sysadmin@grandhotel.vn` | Không | Email tài khoản SysAdmin |
| `SYSADMIN_FULLNAME` | `Hệ Thống Quản Trị Cấp Cao (SysAdmin)` | Không | Tên hiển thị tài khoản SysAdmin |
| `SYSADMIN_PASSWORD` | trống | Khuyến nghị | Mật khẩu khởi tạo cho SysAdmin (tự sinh UUID nếu để trống) |
| `CORS_ALLOWED_ORIGINS` | `http://localhost:5555,http://localhost:2902,http://127.0.0.1:5555,http://127.0.0.1:2902` | Không | Danh sách origin được phép gọi API, phân tách bằng dấu phẩy |
| `BOOKING_HOLD_TTL_SECONDS` | `600` | Không | Thời gian giữ chỗ VietQR mặc định (giây; tự điều chỉnh theo Trust Score / Circuit Breaker) |
| `BOOKING_EXPIRY_SWEEP_MS` | `10000` | Không | Chu kỳ quét giải phóng đơn giữ chỗ hết hạn (mili-giây) |
| `BOOKING_QUEUE_WINDOW_MS` | `1500` | Không | Cửa sổ gom yêu cầu đặt phòng đồng thời cho hàng đợi ưu tiên (mili-giây) |
| `BOOKING_CIRCUIT_BREAKER_WINDOW_DAYS` | `30` | Không | Số ngày tính công suất phòng cho circuit breaker giữ chỗ |
| `BOOKING_CIRCUIT_BREAKER_ELEVATED_THRESHOLD` | `0.30` | Không | Ngưỡng tỷ lệ giữ chỗ kích hoạt trạng thái `ELEVATED` |
| `BOOKING_CIRCUIT_BREAKER_CRITICAL_THRESHOLD` | `0.60` | Không | Ngưỡng tỷ lệ giữ chỗ kích hoạt trạng thái `CRITICAL` |
| `TURNSTILE_ENABLED` | `false` | Không | Bật/tắt xác minh Cloudflare Turnstile khi giữ chỗ hoặc đặt phòng |
| `TURNSTILE_SECRET_KEY` | trống | Khi bật Turnstile | Secret key của Cloudflare Turnstile (bắt buộc khi `TURNSTILE_ENABLED=true`) |

## Hướng dẫn chạy local

### Yêu cầu
- Java JDK 21 trở lên
- MongoDB (local hoặc cluster từ xa)

### Cấu hình và khởi chạy

1. Tạo file `.env` từ `.env.example` và điền `MONGODB_URI`, `JWT_SECRET`, `SYSADMIN_PASSWORD`.
2. Chạy server:

**macOS / Linux:**
```bash
./mvnw spring-boot:run
```

**Windows:**
```cmd
mvnw.cmd spring-boot:run
```

Backend mặc định lắng nghe tại `http://localhost:2402`.

## Kiểm thử

```bash
./mvnw test
```

Bộ test sử dụng cấu hình cô lập trong `src/test/resources/application.yml` và kết nối qua biến `TEST_MONGODB_URI` (mặc định `mongodb://localhost:27017/hotel_management_test`), không sử dụng database production.

## Dữ liệu mẫu (Seed script)

Script `scripts/seed_demo_data.py` (Python 3.11+, cần `pymongo`) nạp dữ liệu mẫu gồm 12 phòng, 55 đơn đặt phòng và 110 giao dịch. Script đọc `MONGODB_URI` từ biến môi trường hoặc `.env`, và hỗ trợ `--db <name>` để chọn database đích:

```bash
python3 scripts/seed_demo_data.py --db hotel_management
```
