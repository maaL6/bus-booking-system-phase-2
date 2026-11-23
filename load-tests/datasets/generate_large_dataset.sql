-- =============================================================================
-- BusBooking - sinh dữ liệu lớn cho kiểm thử hiệu năng / EXPLAIN ANALYZE (Pha 2)
-- =============================================================================
-- Chạy trên database ĐÃ áp Flyway V1–V16 (có thể đã nạp hoặc chưa nạp busbooking_seed.sql).
-- KHÔNG chạy trên database production.
--
--   psql "$DB_URL" -v ON_ERROR_STOP=1 -f generate_large_dataset.sql
--   psql ... -v days_back=30 -v days_ahead=90 -v users=20000 -v vehicles=800 -f generate_large_dataset.sql
--
-- Docker Compose của repo:
--   docker exec -i busbooking-db psql -v ON_ERROR_STOP=1 -U busbooking_user -d busbooking_dev_fresh \
--     < load-tests/datasets/generate_large_dataset.sql
--
-- Mặc định (~20 giây trên laptop): 92 bến xe / 63 tỉnh, 40 nhà xe, 800 xe, 600 tuyến,
-- ~276k chuyến (30 ngày trước -> 90 ngày sau ngày chạy), 20k USER + 5 ADMIN, ~1 triệu booking.
-- Số chuyến tỷ lệ với số xe và số ngày; số booking tỷ lệ với số chuyến.
--
-- Tài khoản sinh ra (mật khẩu chung: Seed@12345, đã xác minh email, ACTIVE):
--   user1@seed.busbooking.test ... user<N>@seed.busbooking.test   (USER)
--   admin1@seed.busbooking.test ... admin5@seed.busbooking.test   (ADMIN)
-- Không tạo SUPER_ADMIN (dùng bootstrap theo Running Guide).
--
-- Bất biến được giữ đúng như nghiệp vụ:
--   * trips.available_seats = seat_capacity - SUM(quantity của booking CONFIRMED)
--   * Trip CANCELLED không có booking CONFIRMED (BR-13)
--   * Một xe không chạy hai chuyến chồng giờ
--   * Booking lưu unit_price = giá Trip, total_amount = unit_price * quantity (BR-11)
-- Kết quả tái lập được (setseed) với cùng tham số và cùng ngày chạy.
-- =============================================================================

\if :{?days_back}   \else \set days_back 30    \endif
\if :{?days_ahead}  \else \set days_ahead 90   \endif
\if :{?users}       \else \set users 20000     \endif
\if :{?operators}   \else \set operators 40    \endif
\if :{?vehicles}    \else \set vehicles 800    \endif
\if :{?route_pairs} \else \set route_pairs 300 \endif

\set ON_ERROR_STOP on
\timing on

BEGIN;

SELECT setseed(0.4242);

-- Chặn chạy lặp: dữ liệu seed được đánh dấu bằng domain email riêng.
DO $guard$
BEGIN
    IF EXISTS (SELECT 1 FROM users WHERE email LIKE '%@seed.busbooking.test')
       OR EXISTS (SELECT 1 FROM bus_operators WHERE email LIKE '%@seed.busbooking.test') THEN
        RAISE EXCEPTION 'Dữ liệu seed lớn đã tồn tại. Dùng database mới hoặc xóa dữ liệu seed trước.';
    END IF;
END;
$guard$;

-- Mốc thời gian theo giờ Việt Nam, làm tròn về đầu ngày.
CREATE TEMP TABLE seed_params ON COMMIT DROP AS
SELECT date_trunc('day', now() AT TIME ZONE 'Asia/Ho_Chi_Minh')  AS today,
       (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::timestamp          AS now_local,
       :days_back::int   AS days_back,
       :days_ahead::int  AS days_ahead;

-- -----------------------------------------------------------------------------
-- 1. Địa điểm: bến xe của 63 tỉnh/thành, các đô thị lớn có nhiều bến.
--    lat/lon (tọa độ gần đúng của tỉnh lỵ) dùng tính quãng đường và thời gian chạy;
--    hub_weight dùng để tuyến tập trung vào các đầu mối như thực tế.
-- -----------------------------------------------------------------------------
CREATE TEMP TABLE seed_provinces (province text, lat numeric, lon numeric, hub_weight int, stations text[]) ON COMMIT DROP;
INSERT INTO seed_provinces VALUES
 ('Hà Nội',21.03,105.85,10,ARRAY['Bến xe Mỹ Đình','Bến xe Giáp Bát','Bến xe Nước Ngầm','Bến xe Gia Lâm','Bến xe Yên Nghĩa']),
 ('Hồ Chí Minh',10.78,106.7,10,ARRAY['Bến xe Miền Đông','Bến xe Miền Đông Mới','Bến xe Miền Tây','Bến xe An Sương','Bến xe Ngã Tư Ga']),
 ('Đà Nẵng',16.05,108.2,6,ARRAY['Bến xe Trung tâm Đà Nẵng','Bến xe Phía Nam Đà Nẵng']),
 ('Hải Phòng',20.86,106.68,4,ARRAY['Bến xe Niệm Nghĩa','Bến xe Lạc Long','Bến xe Cầu Rào']),
 ('Cần Thơ',10.03,105.78,4,ARRAY['Bến xe Trung tâm Cần Thơ','Bến xe Cần Thơ cũ']),
 ('Khánh Hòa',12.24,109.19,4,ARRAY['Bến xe Phía Nam Nha Trang','Bến xe Phía Bắc Nha Trang']),
 ('Lâm Đồng',11.94,108.44,4,ARRAY['Bến xe Liên tỉnh Đà Lạt','Bến xe Bảo Lộc']),
 ('Quảng Ninh',20.95,107.08,3,ARRAY['Bến xe Bãi Cháy','Bến xe Móng Cái','Bến xe Cẩm Phả']),
 ('Thừa Thiên Huế',16.46,107.59,3,ARRAY['Bến xe Phía Nam Huế','Bến xe Phía Bắc Huế']),
 ('Nghệ An',18.67,105.68,3,ARRAY['Bến xe Vinh','Bến xe Bắc Vinh']),
 ('Thanh Hóa',19.81,105.78,3,ARRAY['Bến xe Phía Bắc Thanh Hóa','Bến xe Phía Nam Thanh Hóa']),
 ('Lào Cai',22.48,103.97,2,ARRAY['Bến xe Trung tâm Lào Cai','Bến xe Sa Pa']),
 ('Bà Rịa - Vũng Tàu',10.35,107.08,3,ARRAY['Bến xe Vũng Tàu','Bến xe Bà Rịa']),
 ('Đắk Lắk',12.67,108.04,2,ARRAY['Bến xe Phía Bắc Buôn Ma Thuột','Bến xe Phía Nam Buôn Ma Thuột']),
 ('Bình Định',13.78,109.22,2,ARRAY['Bến xe Quy Nhơn']),
 ('Kiên Giang',10.01,105.08,2,ARRAY['Bến xe Rạch Giá','Bến xe Hà Tiên']),
 ('Ninh Bình',20.25,105.97,2,ARRAY['Bến xe Ninh Bình']),
 ('Hà Giang',22.82,104.98,1,ARRAY['Bến xe Hà Giang']),
 ('Cao Bằng',22.67,106.26,1,ARRAY['Bến xe Cao Bằng']),
 ('Bắc Kạn',22.15,105.83,1,ARRAY['Bến xe Bắc Kạn']),
 ('Tuyên Quang',21.82,105.21,1,ARRAY['Bến xe Tuyên Quang']),
 ('Điện Biên',21.39,103.02,1,ARRAY['Bến xe Điện Biên Phủ']),
 ('Lai Châu',22.4,103.46,1,ARRAY['Bến xe Lai Châu']),
 ('Sơn La',21.33,103.91,1,ARRAY['Bến xe Sơn La','Bến xe Mộc Châu']),
 ('Yên Bái',21.72,104.9,1,ARRAY['Bến xe Yên Bái']),
 ('Hòa Bình',20.82,105.34,1,ARRAY['Bến xe Hòa Bình']),
 ('Thái Nguyên',21.59,105.85,2,ARRAY['Bến xe Thái Nguyên']),
 ('Lạng Sơn',21.85,106.76,1,ARRAY['Bến xe Phía Bắc Lạng Sơn']),
 ('Bắc Giang',21.27,106.19,1,ARRAY['Bến xe Bắc Giang']),
 ('Phú Thọ',21.32,105.4,1,ARRAY['Bến xe Việt Trì']),
 ('Vĩnh Phúc',21.31,105.6,1,ARRAY['Bến xe Vĩnh Yên']),
 ('Bắc Ninh',21.19,106.08,1,ARRAY['Bến xe Bắc Ninh']),
 ('Hải Dương',20.94,106.33,1,ARRAY['Bến xe Hải Dương']),
 ('Hưng Yên',20.65,106.05,1,ARRAY['Bến xe Hưng Yên']),
 ('Thái Bình',20.45,106.34,1,ARRAY['Bến xe Thái Bình']),
 ('Hà Nam',20.54,105.91,1,ARRAY['Bến xe Phủ Lý']),
 ('Nam Định',20.42,106.17,1,ARRAY['Bến xe Nam Định']),
 ('Hà Tĩnh',18.34,105.91,1,ARRAY['Bến xe Hà Tĩnh']),
 ('Quảng Bình',17.47,106.62,1,ARRAY['Bến xe Đồng Hới']),
 ('Quảng Trị',16.82,107.1,1,ARRAY['Bến xe Đông Hà']),
 ('Quảng Nam',15.57,108.47,2,ARRAY['Bến xe Tam Kỳ','Bến xe Hội An']),
 ('Quảng Ngãi',15.12,108.8,1,ARRAY['Bến xe Quảng Ngãi']),
 ('Phú Yên',13.09,109.3,1,ARRAY['Bến xe Tuy Hòa']),
 ('Ninh Thuận',11.57,108.99,1,ARRAY['Bến xe Phan Rang']),
 ('Bình Thuận',10.93,108.1,2,ARRAY['Bến xe Phan Thiết','Bến xe Mũi Né']),
 ('Kon Tum',14.35,108.0,1,ARRAY['Bến xe Kon Tum']),
 ('Gia Lai',13.98,108.0,1,ARRAY['Bến xe Đức Long Gia Lai']),
 ('Đắk Nông',12.0,107.69,1,ARRAY['Bến xe Gia Nghĩa']),
 ('Bình Phước',11.54,106.89,1,ARRAY['Bến xe Đồng Xoài']),
 ('Tây Ninh',11.31,106.1,1,ARRAY['Bến xe Tây Ninh']),
 ('Bình Dương',10.98,106.65,2,ARRAY['Bến xe Bình Dương']),
 ('Đồng Nai',10.95,106.82,2,ARRAY['Bến xe Biên Hòa','Bến xe Long Khánh']),
 ('Long An',10.54,106.41,1,ARRAY['Bến xe Tân An']),
 ('Tiền Giang',10.36,106.36,1,ARRAY['Bến xe Mỹ Tho']),
 ('Bến Tre',10.24,106.38,1,ARRAY['Bến xe Bến Tre']),
 ('Trà Vinh',9.93,106.34,1,ARRAY['Bến xe Trà Vinh']),
 ('Vĩnh Long',10.25,105.97,1,ARRAY['Bến xe Vĩnh Long']),
 ('Đồng Tháp',10.46,105.63,1,ARRAY['Bến xe Cao Lãnh','Bến xe Sa Đéc']),
 ('An Giang',10.39,105.44,1,ARRAY['Bến xe Long Xuyên','Bến xe Châu Đốc']),
 ('Hậu Giang',9.78,105.47,1,ARRAY['Bến xe Vị Thanh']),
 ('Sóc Trăng',9.6,105.97,1,ARRAY['Bến xe Sóc Trăng']),
 ('Bạc Liêu',9.29,105.72,1,ARRAY['Bến xe Bạc Liêu']),
 ('Cà Mau',9.18,105.15,1,ARRAY['Bến xe Cà Mau']);

CREATE TEMP TABLE seed_locations ON COMMIT DROP AS
WITH ins AS (
    INSERT INTO locations (name, province, address)
    SELECT s.station, p.province, 'Số ' || (10 + s.ord * 37 % 400) || ' Quốc lộ, ' || p.province
    FROM seed_provinces p
    CROSS JOIN LATERAL unnest(p.stations) WITH ORDINALITY AS s(station, ord)
    RETURNING id, province
)
SELECT ins.id, ins.province, p.lat, p.lon, p.hub_weight
FROM ins JOIN seed_provinces p USING (province);

-- -----------------------------------------------------------------------------
-- 2. Nhà xe
-- -----------------------------------------------------------------------------
CREATE TEMP TABLE seed_operators ON COMMIT DROP AS
WITH names(base) AS (
    VALUES ('Phương Trang'),('Hoàng Long'),('Thành Bưởi'),('Kumho Samco'),('Mai Linh'),
           ('Hà Sơn Hải Vân'),('Sao Việt'),('Hải Âu'),('Inter Bus Lines'),('Tiến Oanh'),
           ('Cúc Tùng'),('Hưng Long'),('Văn Minh'),('Đức Trọng'),('Thuận Thảo'),
           ('Kim Anh'),('Hạnh Café'),('Tâm Hạnh'),('Liên Hưng'),('Hùng Cường')
),
numbered AS (
    SELECT g AS n,
           (SELECT base FROM names OFFSET ((g - 1) % 20) LIMIT 1)
             || CASE WHEN g > 20 THEN ' ' || ((g - 1) / 20 + 1) ELSE '' END AS name
    FROM generate_series(1, :operators) g
),
ins AS (
    INSERT INTO bus_operators (name, address, phone, email, status, created_at)
    SELECT 'Nhà xe ' || name || ' Seed',
           'Số ' || n || ' Đường Liên tỉnh, Việt Nam',
           '09' || lpad((10000000 + n * 7919 % 89999999)::text, 8, '0'),
           'operator' || n || '@seed.busbooking.test',
           CASE WHEN n % 20 = 0 THEN 'INACTIVE' ELSE 'ACTIVE' END,
           (SELECT today FROM seed_params) - interval '2 years' + n * interval '3 days'
    FROM numbered
    RETURNING id, status
)
SELECT row_number() OVER (ORDER BY id) AS n, id, status FROM ins;

-- -----------------------------------------------------------------------------
-- 3. Xe: chỉ gán vào nhà xe ACTIVE; ~3% bảo dưỡng, ~2% ngừng hoạt động.
-- -----------------------------------------------------------------------------
CREATE TEMP TABLE seed_vehicle_types (k int, vehicle_type text, seat_capacity int, price_factor numeric) ON COMMIT DROP;
INSERT INTO seed_vehicle_types VALUES
 (0,'Giường nằm 40 chỗ',40,1.00),
 (1,'Giường nằm 34 chỗ',34,1.10),
 (2,'Limousine 22 phòng',22,1.60),
 (3,'Limousine 9 chỗ',9,1.40),
 (4,'Ghế ngồi 29 chỗ',29,0.80),
 (5,'Ghế ngồi 45 chỗ',45,0.70);

CREATE TEMP TABLE seed_vehicles ON COMMIT DROP AS
WITH active_ops AS (
    SELECT row_number() OVER (ORDER BY id) - 1 AS i, id FROM seed_operators WHERE status = 'ACTIVE'
),
plan AS (
    SELECT g AS n,
           (SELECT id FROM active_ops WHERE i = g % (SELECT count(*) FROM active_ops)) AS operator_id,
           (g * 7) % 6 AS type_k,
           CASE WHEN g % 33 = 0 THEN 'MAINTENANCE' WHEN g % 50 = 0 THEN 'INACTIVE' ELSE 'ACTIVE' END AS status
    FROM generate_series(1, :vehicles) g
),
ins AS (
    INSERT INTO vehicles (operator_id, license_plate, vehicle_type, seat_capacity, status, created_at)
    SELECT p.operator_id,
           -- Biển dạng 51B12345: mã tỉnh 11-99 + seri + 5 số; tiền tố 'S' tránh trùng dữ liệu thật.
           'S' || (11 + p.n % 89) || chr(65 + p.n % 26) || lpad((p.n % 100000)::text, 5, '0'),
           t.vehicle_type, t.seat_capacity, p.status,
           (SELECT today FROM seed_params) - interval '1 year' + p.n * interval '1 hour'
    FROM plan p JOIN seed_vehicle_types t ON t.k = p.type_k
    RETURNING id, seat_capacity, status, vehicle_type
)
SELECT row_number() OVER (ORDER BY ins.id) - 1 AS i, ins.id, ins.seat_capacity, ins.status, t.price_factor
FROM ins JOIN seed_vehicle_types t USING (vehicle_type);

-- -----------------------------------------------------------------------------
-- 4. Tuyến: :route_pairs cặp địa điểm khác tỉnh, mỗi cặp sinh 2 chiều.
--    Chọn cặp theo trọng số: ưu tiên đầu mối (Hà Nội, HCM, Đà Nẵng...) và tuyến ngắn/trung bình.
--    Quãng đường = khoảng cách đường chim bay x 1,35; tốc độ trung bình 50 km/h + 30 phút ra/vào bến.
-- -----------------------------------------------------------------------------
CREATE TEMP TABLE seed_route_pairs ON COMMIT DROP AS
WITH candidates AS (
    SELECT a.id AS a_id, b.id AS b_id, a.hub_weight * b.hub_weight AS w,
           1.35 * 6371 * 2 * asin(sqrt(
               power(sin(radians(b.lat - a.lat) / 2), 2)
               + cos(radians(a.lat)) * cos(radians(b.lat)) * power(sin(radians(b.lon - a.lon) / 2), 2)
           )) AS road_km
    FROM seed_locations a
    JOIN seed_locations b ON a.id < b.id AND a.province <> b.province
)
SELECT row_number() OVER (ORDER BY rank_key) - 1 AS i, a_id, b_id, road_km,
       GREATEST(45, round(30 + road_km / 50 * 60 * (0.9 + random() * 0.2)))::int AS duration
FROM (
    SELECT c.*, -ln(1 - random()) / (w / (1 + road_km / 250)) AS rank_key FROM candidates c
) weighted
ORDER BY rank_key
LIMIT :route_pairs;

CREATE TEMP TABLE seed_routes ON COMMIT DROP AS
WITH ins AS (
    INSERT INTO routes (origin_id, destination_id, estimated_duration_minutes, status)
    SELECT o, d, duration, CASE WHEN i % 40 = 39 THEN 'INACTIVE' ELSE 'ACTIVE' END
    FROM seed_route_pairs
    CROSS JOIN LATERAL (VALUES (a_id, b_id), (b_id, a_id)) AS dir(o, d)
    ON CONFLICT (origin_id, destination_id) DO NOTHING
    RETURNING id, origin_id, destination_id, estimated_duration_minutes, status
)
SELECT p.i AS pair_i, ins.*,
       (ins.origin_id = p.a_id) AS forward
FROM ins
JOIN seed_route_pairs p ON (ins.origin_id, ins.destination_id) IN ((p.a_id, p.b_id), (p.b_id, p.a_id));

-- -----------------------------------------------------------------------------
-- 5. Chuyến: mỗi xe ACTIVE chạy con thoi trên một cặp tuyến ACTIVE (đi rồi về),
--    nghỉ 1-3 giờ giữa hai chuyến => không chồng giờ trên cùng một xe.
--    Giờ khởi hành làm tròn 15 phút. Chuyến quá khứ: COMPLETED (~95%) / CANCELLED;
--    đang chạy: IN_PROGRESS; tương lai: SCHEDULED (~97%) / CANCELLED.
-- -----------------------------------------------------------------------------
CREATE TEMP TABLE seed_vehicle_assignment ON COMMIT DROP AS
WITH active_pairs AS (
    SELECT DISTINCT pair_i FROM seed_routes r
    WHERE status = 'ACTIVE'
      AND (SELECT count(*) FROM seed_routes r2 WHERE r2.pair_i = r.pair_i AND r2.status = 'ACTIVE') = 2
),
ap AS (SELECT row_number() OVER (ORDER BY pair_i) - 1 AS k, pair_i FROM active_pairs),
av AS (SELECT row_number() OVER (ORDER BY id) - 1 AS k, id, seat_capacity, price_factor
       FROM seed_vehicles WHERE status = 'ACTIVE')
SELECT av.id AS vehicle_id, av.seat_capacity, av.price_factor, ap.pair_i
FROM av JOIN ap ON ap.k = av.k % (SELECT count(*) FROM ap);

CREATE TEMP TABLE seed_trip_plan ON COMMIT DROP AS
WITH RECURSIVE chain AS (
    -- Chuyến đầu tiên của mỗi xe: lệch giờ ngẫu nhiên trong ngày đầu.
    SELECT va.vehicle_id, va.seat_capacity, va.price_factor, va.pair_i,
           1 AS leg,
           (SELECT today - days_back * interval '1 day' FROM seed_params)
             + (floor(random() * 96) * interval '15 minutes') AS dep
    FROM seed_vehicle_assignment va
    UNION ALL
    SELECT c.vehicle_id, c.seat_capacity, c.price_factor, c.pair_i,
           c.leg + 1,
           c.dep + r.estimated_duration_minutes * interval '1 minute'
                 + ((4 + floor(random() * 9)) * interval '15 minutes')   -- nghỉ 1h - 3h
    FROM chain c
    JOIN seed_routes r ON r.pair_i = c.pair_i AND r.forward = (c.leg % 2 = 1)
    WHERE c.dep < (SELECT today + days_ahead * interval '1 day' FROM seed_params)
)
SELECT c.vehicle_id, c.seat_capacity, r.id AS route_id,
       date_trunc('hour', c.dep) + floor(extract(minute FROM c.dep) / 15) * interval '15 minutes' AS departure_time,
       r.estimated_duration_minutes AS duration,
       -- Giá ~ 60k + 1.100đ/phút, nhân hệ số loại xe, làm tròn 10.000đ.
       round((60000 + r.estimated_duration_minutes * 1100) * c.price_factor / 10000) * 10000 AS price
FROM chain c
JOIN seed_routes r ON r.pair_i = c.pair_i AND r.forward = (c.leg % 2 = 1)
WHERE c.dep < (SELECT today + days_ahead * interval '1 day' FROM seed_params);

CREATE TEMP TABLE seed_trips ON COMMIT DROP AS
WITH ins AS (
    INSERT INTO trips (route_id, vehicle_id, departure_time, arrival_time, price, available_seats, status, created_at)
    SELECT t.route_id, t.vehicle_id, t.departure_time,
           t.departure_time + t.duration * interval '1 minute',
           t.price, t.seat_capacity,
           CASE
               WHEN random() < CASE WHEN t.departure_time < sp.now_local THEN 0.05 ELSE 0.03 END THEN 'CANCELLED'
               WHEN t.departure_time + t.duration * interval '1 minute' <= sp.now_local THEN 'COMPLETED'
               WHEN t.departure_time <= sp.now_local THEN 'IN_PROGRESS'
               ELSE 'SCHEDULED'
           END,
           -- Mở bán 7-60 ngày trước giờ chạy, nhưng không sau thời điểm hiện tại.
           LEAST(t.departure_time - (7 + floor(random() * 53)) * interval '1 day',
                 sp.now_local - floor(random() * 72) * interval '1 hour')
    FROM seed_trip_plan t CROSS JOIN seed_params sp
    ORDER BY t.departure_time, t.vehicle_id
    RETURNING id, vehicle_id, departure_time, price, available_seats AS capacity, status, created_at
)
SELECT * FROM ins;

-- -----------------------------------------------------------------------------
-- 6. Người dùng: :users USER + 5 ADMIN, cùng mật khẩu Seed@12345 (BCrypt cost 10).
-- -----------------------------------------------------------------------------
CREATE TEMP TABLE seed_names ON COMMIT DROP AS
SELECT ARRAY['Nguyễn','Trần','Lê','Phạm','Hoàng','Huỳnh','Phan','Vũ','Võ','Đặng','Bùi','Đỗ','Hồ','Ngô','Dương','Lý'] AS ho,
       ARRAY['Văn','Thị','Đức','Minh','Ngọc','Thanh','Quốc','Hữu','Thu','Gia','Hoài','Bảo'] AS dem,
       ARRAY['An','Bình','Châu','Dũng','Giang','Hà','Hải','Hạnh','Hiếu','Hoa','Hùng','Huy','Khánh','Lan','Linh',
             'Long','Mai','Nam','Nga','Phúc','Phương','Quân','Sơn','Tâm','Thảo','Trang','Trung','Tú','Vy','Yến'] AS ten;

INSERT INTO users (full_name, email, password, phone, role_id, status, email_verified, created_at, updated_at)
SELECT n.ho[1 + g % 16] || ' ' || n.dem[1 + (g / 16) % 12] || ' ' || n.ten[1 + (g * 7) % 30],
       'user' || g || '@seed.busbooking.test',
       '$2a$10$52N8RHdZOSsihnpB.E6HmOqOZh2byLR6o3QalPhIbMUmQT6Zgwcv2',
       (ARRAY['03','05','07','08','09'])[1 + g % 5] || lpad((g * 104729 % 100000000)::text, 8, '0'),
       (SELECT id FROM roles WHERE name = 'USER'),
       CASE WHEN g % 200 = 0 THEN 'INACTIVE' ELSE 'ACTIVE' END,
       true,
       sp.today - interval '1 year' + (g::numeric / :users) * interval '360 days',
       sp.today - interval '1 year' + (g::numeric / :users) * interval '360 days'
FROM generate_series(1, :users) g CROSS JOIN seed_names n CROSS JOIN seed_params sp;

INSERT INTO users (full_name, email, password, phone, role_id, status, email_verified)
SELECT 'Quản trị viên Seed ' || g,
       'admin' || g || '@seed.busbooking.test',
       '$2a$10$52N8RHdZOSsihnpB.E6HmOqOZh2byLR6o3QalPhIbMUmQT6Zgwcv2',
       '090000000' || g,
       (SELECT id FROM roles WHERE name = 'ADMIN'),
       'ACTIVE', true
FROM generate_series(1, 5) g;

CREATE TEMP TABLE seed_users ON COMMIT DROP AS
SELECT row_number() OVER (ORDER BY id) - 1 AS i, id, full_name, phone
FROM users
WHERE email LIKE 'user%@seed.busbooking.test';

-- -----------------------------------------------------------------------------
-- 7. Booking: tỷ lệ lấp đầy mục tiêu theo trạng thái/khoảng cách tới giờ khởi hành.
--    Mỗi booking 1-4 vé (lệch về 1-2), dừng khi chạm mục tiêu => không vượt capacity.
--    Booking của chuyến CANCELLED đều CANCELLED; ~7% booking khác bị hủy.
--    ~20% booking của một user đứng tên hành khách khác.
-- -----------------------------------------------------------------------------
CREATE TEMP TABLE seed_booking_plan ON COMMIT DROP AS
WITH targets AS (
    SELECT t.id AS trip_id, t.price, t.capacity, t.status, t.departure_time, t.created_at,
           floor(t.capacity * CASE
               WHEN t.status = 'CANCELLED' THEN random() * 0.3
               WHEN t.departure_time <= sp.now_local THEN 0.35 + random() * 0.65
               WHEN t.departure_time < sp.now_local + interval '3 days' THEN 0.30 + random() * 0.60
               WHEN t.departure_time < sp.now_local + interval '14 days' THEN 0.10 + random() * 0.50
               WHEN t.departure_time < sp.now_local + interval '45 days' THEN random() * 0.30
               ELSE random() * 0.10
           END)::int AS target_seats
    FROM seed_trips t CROSS JOIN seed_params sp
),
attempts AS (
    SELECT t.*, k,
           (ARRAY[1,1,1,1,2,2,2,3,3,4])[1 + floor(random() * 10)::int] AS quantity
    FROM targets t
    CROSS JOIN LATERAL generate_series(1, t.target_seats) k   -- đủ số lượt kể cả khi toàn vé lẻ
    WHERE t.target_seats > 0
),
cumulative AS (
    SELECT a.*, sum(quantity) OVER (PARTITION BY trip_id ORDER BY k) AS seats_so_far
    FROM attempts a
)
SELECT trip_id, price, quantity, status AS trip_status,
       created_at + random() * (LEAST(departure_time, (SELECT now_local FROM seed_params)) - created_at) AS booked_at,
       (SELECT count(*) FROM seed_users) AS user_count
FROM cumulative
WHERE seats_so_far <= target_seats;

INSERT INTO bookings (booking_code, user_id, trip_id, passenger_name, passenger_phone,
                      quantity, unit_price, total_amount, status, booked_at)
SELECT 'BKS' || lpad(b.n::text, 17, '0'),
       u.id, b.trip_id,
       CASE WHEN b.n % 5 = 0 THEN n2.ho[1 + b.n % 16] || ' ' || n2.ten[1 + (b.n * 3) % 30] ELSE u.full_name END,
       CASE WHEN b.n % 5 = 0 THEN '09' || lpad((b.n * 7919 % 100000000)::text, 8, '0') ELSE u.phone END,
       b.quantity, b.price, b.price * b.quantity,
       CASE WHEN b.trip_status = 'CANCELLED' OR random() < 0.07 THEN 'CANCELLED' ELSE 'CONFIRMED' END,
       b.booked_at
FROM (
    SELECT p.*, row_number() OVER (ORDER BY p.booked_at, p.trip_id) AS n,
           -- Phân bố lệch: 1% user (khách quen) giữ ~20% booking, còn lại chia đều.
           CASE WHEN random() < 0.2 THEN floor(random() * GREATEST(p.user_count / 100, 1))
                ELSE floor(random() * p.user_count) END::int AS user_i
    FROM seed_booking_plan p
) b
JOIN seed_users u ON u.i = b.user_i
CROSS JOIN seed_names n2;

-- -----------------------------------------------------------------------------
-- 8. Đồng bộ ghế trống: available_seats = capacity - ghế CONFIRMED.
-- -----------------------------------------------------------------------------
UPDATE trips t
SET available_seats = st.capacity - b.confirmed
FROM seed_trips st
JOIN (SELECT trip_id, sum(quantity)::int AS confirmed
      FROM bookings WHERE status = 'CONFIRMED' GROUP BY trip_id) b ON b.trip_id = st.id
WHERE t.id = st.id;

-- -----------------------------------------------------------------------------
-- 9. Kiểm tra bất biến; lỗi => rollback toàn bộ.
-- -----------------------------------------------------------------------------
DO $check$
DECLARE bad bigint;
BEGIN
    SELECT count(*) INTO bad
    FROM trips t JOIN vehicles v ON v.id = t.vehicle_id
    LEFT JOIN (SELECT trip_id, sum(quantity) AS s FROM bookings WHERE status = 'CONFIRMED' GROUP BY trip_id) b
           ON b.trip_id = t.id
    WHERE t.id IN (SELECT id FROM seed_trips)
      AND t.available_seats <> v.seat_capacity - COALESCE(b.s, 0);
    IF bad > 0 THEN RAISE EXCEPTION 'Sai lệch ghế trống ở % chuyến', bad; END IF;

    SELECT count(*) INTO bad
    FROM bookings b JOIN trips t ON t.id = b.trip_id
    WHERE t.status = 'CANCELLED' AND b.status = 'CONFIRMED';
    IF bad > 0 THEN RAISE EXCEPTION '% booking CONFIRMED trên chuyến CANCELLED', bad; END IF;

    SELECT count(*) INTO bad
    FROM (SELECT departure_time,
                 lag(arrival_time) OVER (PARTITION BY vehicle_id ORDER BY departure_time) AS prev_arrival
          FROM trips WHERE id IN (SELECT id FROM seed_trips)) x
    WHERE departure_time < prev_arrival;
    IF bad > 0 THEN RAISE EXCEPTION '% cặp chuyến chồng giờ trên cùng xe', bad; END IF;
END;
$check$;

COMMIT;

ANALYZE;

-- Tóm tắt
SELECT 'locations' AS bang, count(*) FROM locations
UNION ALL SELECT 'bus_operators', count(*) FROM bus_operators
UNION ALL SELECT 'vehicles', count(*) FROM vehicles
UNION ALL SELECT 'routes', count(*) FROM routes
UNION ALL SELECT 'trips', count(*) FROM trips
UNION ALL SELECT 'users', count(*) FROM users
UNION ALL SELECT 'bookings', count(*) FROM bookings;

SELECT status, count(*) AS trips FROM trips GROUP BY status ORDER BY status;
SELECT status, count(*) AS bookings, sum(quantity) AS seats FROM bookings GROUP BY status ORDER BY status;
