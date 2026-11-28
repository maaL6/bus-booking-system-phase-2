# EXPLAIN cho V17 — chọn index truy vấn

Ngày đo: 2026-11-26. Task 1 của Phase 2 đợt 1 (nhánh `perf/v17-query-indexes`).

## Môi trường

- Database `busbooking-seedtest` (PostgreSQL 16, Docker, `shared_buffers=128MB`, `work_mem=4MB`), Flyway V1–V16.
- Dữ liệu: 276.200 chuyến (`SCHEDULED` 200.327, `COMPLETED` 65.614, `CANCELLED` 9.711, `IN_PROGRESS` 548), 1.028.540 booking (`CONFIRMED` 939.362), 602 tuyến, 96 địa điểm, 803 xe, 42 nhà xe, 20.005 user.
- `departure_time` trải từ `2026-10-24 00:00` đến `2027-02-20 23:45` (giờ Việt Nam, TIMESTAMP không múi giờ). "Bây giờ" chọn là `2026-11-26 08:00:00`, nằm trong khoảng đó (~194k chuyến `SCHEDULED` còn đặt được).
- Giá trị thật dùng khi đo:
  - Tuyến đông chuyến nhất: route 191 = origin 12 → destination 81 (1.395 chuyến); ngày `2026-11-30` (12 chuyến khớp).
  - User nhiều booking nhất: user 50 (1.145 booking).
  - Chuyến nhiều booking nhất: trip 29856 (29 booking).
  - Xe 455 (không có chuyến nào — trường hợp xấu nhất của kiểm tra tồn tại, đúng là lúc xóa xe được phép), nhà xe 22 (không có xe hoạt động), destination 7 (nhiều tuyến nhất, 22).
- Mỗi câu chạy `EXPLAIN (ANALYZE, BUFFERS)` ba lần, ghi lần thứ ba (cache đã ấm). Tham số `?` được thay bằng hằng: đó chính là "custom plan" PostgreSQL lập cho các lần chạy prepared statement (xem mục "Custom plan và generic plan").

## Step 1 — SQL thật của ứng dụng

Lấy từ `./mvnw -B -ntp test -Dtest=TripBookingIntegrationTest,PaginationIntegrationTest -Dlogging.level.org.hibernate.SQL=debug` (Hibernate 7). `countSeats` không chạy trong hai lớp test này nên lấy từ cùng lệnh chạy cho `-Dtest='*IntegrationTest'`; các truy vấn theo `vehicle_id` cũng lấy từ lần chạy đó.

**Kết luận về `status`:** trong cả hai truy vấn tìm chuyến (trang và `count`), `te1_0.status='SCHEDULED'` là **hằng** trong SQL (JPQL dùng `TripStatus.SCHEDULED` literal), nên index bộ phận `WHERE status = 'SCHEDULED'` dùng được. Ngược lại, `countSeats` truyền `status` là **tham số `?`** (`be1_0.status=?`), và admin trip list cũng truyền `status` qua tham số.

Ba điều kiện lọc tuỳ chọn của tìm chuyến hiện có dạng `(?=true or ...)`.

1. Tìm chuyến có lọc — trang (cũng là câu "không lọc", chỉ khác giá trị cờ skip):
```sql
select te1_0.id,te1_0.arrival_time,...,v1_0.vehicle_type
from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id join locations o1_0 on o1_0.id=r1_0.origin_id
  join locations d1_0 on d1_0.id=r1_0.destination_id join vehicles v1_0 on v1_0.id=te1_0.vehicle_id
  join bus_operators o2_0 on o2_0.id=v1_0.operator_id
where te1_0.status='SCHEDULED' and te1_0.departure_time>? and (?=true or o1_0.id=?) and (?=true or d1_0.id=?)
  and (?=true or (te1_0.departure_time>=? and te1_0.departure_time<?))
order by te1_0.departure_time,te1_0.id fetch first ? rows only
```
   (trang sau thêm `offset ? rows`.)
2. Tìm chuyến có lọc — count (cũng là câu "không lọc"):
```sql
select count(te1_0.id) from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id
where te1_0.status='SCHEDULED' and te1_0.departure_time>? and (?=true or r1_0.origin_id=?) and (?=true or r1_0.destination_id=?)
  and (?=true or (te1_0.departure_time>=? and te1_0.departure_time<?))
```
3. Lịch sử booking của user — trang và count:
```sql
select be1_0.id,be1_0.booked_at,...,be1_0.user_id from bookings be1_0 where be1_0.user_id=?
order by be1_0.booked_at desc,be1_0.id desc fetch first ? rows only
select count(*) from bookings be1_0 where be1_0.user_id=?
```
4. `countSeats`:
```sql
select coalesce(sum(be1_0.quantity),0) from bookings be1_0 where be1_0.trip_id=? and be1_0.status=?
```
5. Truy vấn theo `vehicle_id` (native, `SpringDataVehicleRepository` và `SpringDataBusOperatorRepository`):
```sql
SELECT EXISTS (SELECT 1 FROM trips WHERE vehicle_id = ?)
SELECT EXISTS (SELECT 1 FROM trips WHERE vehicle_id = ? AND status IN ('SCHEDULED', 'IN_PROGRESS'))
SELECT EXISTS (SELECT 1 FROM vehicles vehicle WHERE vehicle.operator_id = ? AND vehicle.status IN ('ACTIVE', 'MAINTENANCE'))
    OR EXISTS (SELECT 1 FROM trips trip JOIN vehicles vehicle ON vehicle.id = trip.vehicle_id
               WHERE vehicle.operator_id = ? AND trip.status IN ('SCHEDULED', 'IN_PROGRESS'))
```
6. Truy vấn duy nhất lọc `routes.destination_id` (admin route search):
```sql
select ... from routes re1_0 join locations o1_0 ... join locations d1_0 ...
where (? is null or re1_0.origin_id=?) and (? is null or re1_0.destination_id=?) and (? is null or re1_0.status=?)
order by lower(o1_0.province),lower(o1_0.name),lower(d1_0.province),lower(d1_0.name),re1_0.id
```

Hai dạng câu tìm chuyến được đo (theo quyết định của controller):

- **Dạng (a)** — SQL ứng dụng phát ra hôm nay, cờ skip giữ nguyên dạng `(false=true or ...)` / `(true=true or ...)`.
- **Dạng (b)** — dạng động mà Task 2 sẽ sinh: không cờ skip, chỉ có điều kiện của tham số có mặt, `status = 'SCHEDULED'` là hằng. Câu `count` không lọc vẫn giữ `join routes` như JPQL hiện tại.

Câu SQL đầy đủ (giá trị đã thay) nằm trong mỗi khối plan bên dưới qua tên truy vấn; danh sách cột của câu trang giống hệt log Hibernate ở trên.

## Tóm tắt

| Truy vấn | Trước V17 (ms) | Sau V17 (ms) | Quét chính sau V17 (bỏ PK của bảng tra cứu) |
|---|---:|---:|---|
| Q1a — Tìm chuyến lọc điểm đi + điểm đến + ngày — trang (app hiện tại) | 6.883 | 0.145 | Index Scan using uk_routes_origin_destination; Index Scan using idx_trips_route_departure |
| Q2a — Tìm chuyến lọc điểm đi + điểm đến + ngày — count (app hiện tại) | 6.624 | 0.072 | Index Scan using uk_routes_origin_destination; Index Scan using idx_trips_route_departure |
| Q3a — Tìm chuyến không lọc — trang (app hiện tại) | 58.188 | 0.204 | Index Scan using idx_trips_departure_id; Index Scan using routes_pkey |
| Q4a — Tìm chuyến không lọc — count (app hiện tại) | 14.495 | 15.365 | Parallel Seq Scan on trips; Seq Scan on routes |
| Q1b — Tìm chuyến lọc điểm đi + điểm đến + ngày — trang (dạng động Task 2) | 6.910 | 0.135 | Index Scan using uk_routes_origin_destination; Index Scan using idx_trips_route_departure |
| Q2b — Tìm chuyến lọc điểm đi + điểm đến + ngày — count (dạng động Task 2) | 6.682 | 0.071 | Index Scan using uk_routes_origin_destination; Index Scan using idx_trips_route_departure |
| Q3b — Tìm chuyến không lọc — trang (dạng động Task 2) | 58.959 | 0.224 | Index Scan using idx_trips_departure_id; Index Scan using routes_pkey |
| Q4b — Tìm chuyến không lọc — count (dạng động Task 2) | 14.555 | 13.880 | Parallel Seq Scan on trips; Seq Scan on routes |
| Q5 — Lịch sử booking của user — trang | 13.247 | 0.027 | Index Scan using idx_bookings_user_booked |
| Q5c — Lịch sử booking của user — count | 13.175 | 0.113 | Index Only Scan using idx_bookings_user_booked |
| Q6 — countSeats của một chuyến | 18.769 | 0.036 | Index Only Scan using idx_bookings_trip_confirmed |
| X1 — Vehicle hasAnyTrips (xe không có chuyến) | 9.083 | 0.041 | Index Only Scan using idx_trips_vehicle_id |
| X2 — Vehicle hasOperationalTrips (xe không có chuyến) | 15.353 | 0.023 | Index Scan using idx_trips_vehicle_id |
| X3 — Operator hasOperationalDependencies (nhà xe không có xe hoạt động) | 0.070 | 0.079 | Seq Scan on vehicles; Bitmap Index Scan on idx_trips_vehicle_id |
| X4 — Admin route search lọc destination_id | 0.142 | 0.144 | Seq Scan on routes |

"Sau V17" là bộ index cuối cùng (5 index, đã bỏ `idx_routes_destination_id`). Khi thử cả 6 ứng viên, plan của các câu giống hệt; X4 khi có `idx_routes_destination_id` vẫn là `Seq Scan on routes` (0,150 ms so với 0,142 ms trước).

## Áp luật chốt

| Ứng viên | Có trong plan của | Execution Time | Quyết định | Dạng tìm chuyến biện minh |
|---|---|---|---|---|
| `idx_trips_route_departure` | Q1a, Q2a, Q1b, Q2b | 6,9 → 0,14 ms (trang); 6,6 → 0,07 ms (count) | **Giữ** | Cả (a) và (b) |
| `idx_trips_departure_id` | Q3a, Q3b (và generic plan của Q2, xem dưới) | 58 → 0,2 ms | **Giữ** | Cả (a) và (b) |
| `idx_trips_vehicle_id` | X1, X2 (X3 có trong plan nhưng không thực thi) | 9,1 → 0,04 ms; 15,4 → 0,02 ms | **Giữ** | — |
| `idx_routes_destination_id` | Không plan nào (X4 vẫn Seq Scan trên 602 dòng) | 0,142 → 0,150 ms | **Loại** | — |
| `idx_bookings_user_booked` | Q5, Q5c | 13,2 → 0,03 ms (trang); 13,2 → 0,11 ms (count, Index Only Scan) | **Giữ** | — |
| `idx_bookings_trip_confirmed` | Q6 | 18,8 → 0,04 ms (Index Only Scan) | **Giữ** | — |

Lý do loại `idx_routes_destination_id`: bảng `routes` chỉ 602 dòng nằm trong vài trang, PostgreSQL chọn Seq Scan cả khi có index; truy vấn duy nhất lọc `destination_id` (admin route search) dùng dạng `(? is null or ...)` và không nhanh hơn. Các truy vấn tìm chuyến lọc theo điểm đi + điểm đến đã đi qua unique index `uk_routes_origin_destination`.

Không cải thiện: Q4a/Q4b (`count` tìm chuyến không lọc) vẫn Parallel Seq Scan trên `trips` (~14–15 ms) vì phải đếm ~194k/276k dòng; không index nào trong danh sách giúp được và không có ứng viên nào bị giữ chỉ nhờ câu này.

## Custom plan và generic plan

PgJDBC chuyển sang server-side prepared statement sau 5 lần chạy, và PostgreSQL có thể chuyển sang generic plan (không biết giá trị tham số). Đã kiểm tra bằng `PREPARE`, `EXECUTE` 6–7 lần rồi `EXPLAIN (ANALYZE, BUFFERS) EXECUTE`, với `plan_cache_mode = auto` (bộ đếm trong `pg_prepared_statements` tính cả lần EXPLAIN):

- `countSeats` (Q6, `status` là tham số): `custom_plans = 8, generic_plans = 0` — PostgreSQL giữ custom plan vì generic plan đắt hơn nhiều, nên vẫn dùng `idx_bookings_trip_confirmed` (0,010 ms). Với `force_generic_plan`, plan là Parallel Seq Scan trên `bookings` (20,2 ms) vì điều kiện `status = $2` không chứng minh được `status = 'CONFIRMED'`.
- Tìm chuyến có lọc dạng (a), `count`: `custom_plans = 7, generic_plans = 0`, dùng `idx_trips_route_departure` (0,015 ms). Với `force_generic_plan`, cờ skip không gập được nên plan là Bitmap Index Scan trên `idx_trips_departure_id` theo `departure_time > $1` rồi lọc 191.765 dòng (19,3 ms). Dạng (b) của Task 2 loại bỏ rủi ro này.

```
QUERY PLAN                                                                       
 Aggregate  (cost=8.61..8.62 rows=1 width=8) (actual time=0.006..0.006 rows=1 loops=1)
   Buffers: shared hit=4
   ->  Index Only Scan using idx_bookings_trip_confirmed on bookings be1_0  (cost=0.42..8.58 rows=9 width=4) (actual time=0.003..0.004 rows=28 loops=1)
         Index Cond: (trip_id = '29856'::bigint)
         Heap Fetches: 0
         Buffers: shared hit=4
 Planning Time: 0.024 ms
 Execution Time: 0.010 ms
(8 rows)
 name | generic_plans | custom_plans 
------+---------------+--------------
 q6   |             0 |            8
                                                                                                                                   QUERY PLAN                                                                                                                                    
 Aggregate  (cost=24.82..24.83 rows=1 width=8) (actual time=0.009..0.009 rows=1 loops=1)
   Buffers: shared hit=16
   ->  Nested Loop  (cost=0.70..24.81 rows=3 width=8) (actual time=0.004..0.008 rows=12 loops=1)
         Buffers: shared hit=16
         ->  Index Scan using uk_routes_origin_destination on routes r1_0  (cost=0.28..8.29 rows=1 width=8) (actual time=0.002..0.002 rows=1 loops=1)
               Index Cond: ((origin_id = '12'::bigint) AND (destination_id = '81'::bigint))
               Buffers: shared hit=3
         ->  Index Scan using idx_trips_route_departure on trips te1_0  (cost=0.42..16.49 rows=3 width=16) (actual time=0.002..0.004 rows=12 loops=1)
               Index Cond: ((route_id = r1_0.id) AND (departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND (departure_time >= '2026-11-30 00:00:00'::timestamp without time zone) AND (departure_time < '2026-12-01 00:00:00'::timestamp without time zone))
               Buffers: shared hit=13
 Planning:
   Buffers: shared hit=6
 Planning Time: 0.081 ms
 Execution Time: 0.015 ms
(14 rows)
 name | generic_plans | custom_plans 
------+---------------+--------------
 q6   |             0 |            8
 q2   |             0 |            7
(2 rows)
                                                                      QUERY PLAN                                                                       
 Aggregate  (cost=8618.30..8618.31 rows=1 width=8) (actual time=19.261..19.263 rows=1 loops=1)
   Buffers: shared hit=3784 read=743
   ->  Hash Join  (cost=1559.90..8596.79 rows=8606 width=8) (actual time=14.020..19.259 rows=12 loops=1)
         Hash Cond: (te1_0.route_id = r1_0.id)
         Buffers: shared hit=3784 read=743
         ->  Bitmap Heap Scan on trips te1_0  (cost=1542.94..8490.90 rows=33641 width=16) (actual time=7.766..19.142 rows=2211 loops=1)
               Recheck Cond: ((departure_time > $1) AND ((status)::text = 'SCHEDULED'::text))
               Filter: ($6 OR ((departure_time >= $7) AND (departure_time < $8)))
               Rows Removed by Filter: 191765
               Heap Blocks: exact=3775
               Buffers: shared hit=3778 read=743
               ->  Bitmap Index Scan on idx_trips_departure_id  (cost=0.00..1534.53 rows=66948 width=0) (actual time=7.324..7.324 rows=193976 loops=1)
                     Index Cond: (departure_time > $1)
                     Buffers: shared hit=3 read=743
         ->  Hash  (cost=15.03..15.03 rows=154 width=8) (actual time=0.032..0.033 rows=1 loops=1)
               Buckets: 1024  Batches: 1  Memory Usage: 9kB
               Buffers: shared hit=6
               ->  Seq Scan on routes r1_0  (cost=0.00..15.03 rows=154 width=8) (actual time=0.013..0.031 rows=1 loops=1)
                     Filter: (($2 OR (origin_id = $3)) AND ($4 OR (destination_id = $5)))
                     Rows Removed by Filter: 601
                     Buffers: shared hit=6
 Planning:
   Buffers: shared hit=6
 Planning Time: 0.079 ms
 Execution Time: 19.303 ms
(25 rows)
                                                               QUERY PLAN                                                               
 Finalize Aggregate  (cost=24955.60..24955.60 rows=1 width=8) (actual time=19.367..20.231 rows=1 loops=1)
   Buffers: shared hit=2177 read=15350
   ->  Gather  (cost=24955.38..24955.59 rows=2 width=8) (actual time=19.319..20.228 rows=3 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=2177 read=15350
         ->  Partial Aggregate  (cost=23955.38..23955.39 rows=1 width=8) (actual time=18.258..18.258 rows=1 loops=3)
               Buffers: shared hit=2177 read=15350
               ->  Parallel Seq Scan on bookings be1_0  (cost=0.00..23955.38 rows=2 width=4) (actual time=1.278..18.255 rows=9 loops=3)
                     Filter: ((trip_id = $1) AND ((status)::text = $2))
                     Rows Removed by Filter: 342837
                     Buffers: shared hit=2177 read=15350
 Planning Time: 0.043 ms
 Execution Time: 20.239 ms
(14 rows)
```

## Trước V17

### Q1a — Tìm chuyến lọc điểm đi + điểm đến + ngày — trang (app hiện tại)

```sql
select te1_0.id,te1_0.arrival_time,te1_0.available_seats,te1_0.created_at,te1_0.departure_time,te1_0.price,te1_0.route_id,r1_0.id,r1_0.destination_id,d1_0.id,d1_0.address,d1_0.name,d1_0.province,r1_0.estimated_duration_minutes,r1_0.origin_id,o1_0.id,o1_0.address,o1_0.name,o1_0.province,r1_0.status,te1_0.status,te1_0.vehicle_id,v1_0.id,v1_0.created_at,v1_0.license_plate,v1_0.operator_id,o2_0.id,o2_0.address,o2_0.created_at,o2_0.email,o2_0.name,o2_0.phone,o2_0.status,v1_0.seat_capacity,v1_0.status,v1_0.vehicle_type from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id join locations o1_0 on o1_0.id=r1_0.origin_id join locations d1_0 on d1_0.id=r1_0.destination_id join vehicles v1_0 on v1_0.id=te1_0.vehicle_id join bus_operators o2_0 on o2_0.id=v1_0.operator_id where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00' and (false=true or o1_0.id=12) and (false=true or d1_0.id=81) and (false=true or (te1_0.departure_time>='2026-11-30 00:00:00' and te1_0.departure_time<'2026-12-01 00:00:00')) order by te1_0.departure_time,te1_0.id fetch first 20 rows only
```

```
 Limit  (cost=8927.82..8928.06 rows=2 width=445) (actual time=5.913..6.803 rows=12 loops=1)
   Buffers: shared hit=3453 read=2414
   ->  Gather Merge  (cost=8927.82..8928.06 rows=2 width=445) (actual time=5.912..6.801 rows=12 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=3453 read=2414
         ->  Sort  (cost=7927.80..7927.80 rows=1 width=445) (actual time=4.836..4.837 rows=4 loops=3)
               Sort Key: te1_0.departure_time, te1_0.id
               Sort Method: quicksort  Memory: 27kB
               Buffers: shared hit=3453 read=2414
               Worker 0:  Sort Method: quicksort  Memory: 27kB
               Worker 1:  Sort Method: quicksort  Memory: 27kB
               ->  Nested Loop  (cost=8.72..7927.79 rows=1 width=445) (actual time=2.226..4.822 rows=4 loops=3)
                     Buffers: shared hit=3423 read=2414
                     ->  Nested Loop  (cost=8.58..7927.61 rows=1 width=313) (actual time=2.222..4.816 rows=4 loops=3)
                           Buffers: shared hit=3397 read=2414
                           ->  Nested Loop  (cost=8.31..7927.28 rows=1 width=248) (actual time=2.216..4.805 rows=4 loops=3)
                                 Buffers: shared hit=3359 read=2414
                                 ->  Nested Loop  (cost=8.31..7924.07 rows=1 width=175) (actual time=2.212..4.792 rows=4 loops=3)
                                       Buffers: shared hit=3335 read=2414
                                       ->  Hash Join  (cost=8.31..7920.86 rows=1 width=102) (actual time=2.205..4.775 rows=4 loops=3)
                                             Hash Cond: (te1_0.route_id = r1_0.id)
                                             Buffers: shared hit=3311 read=2414
                                             ->  Parallel Seq Scan on trips te1_0  (cost=0.00..7910.67 rows=716 width=67) (actual time=1.239..4.707 rows=737 loops=3)
                                                   Filter: ((departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND (departure_time >= '2026-11-30 00:00:00'::timestamp without time zone) AND (departure_time < '2026-12-01 00:00:00'::timestamp without time zone) AND ((status)::text = 'SCHEDULED'::text))
                                                   Rows Removed by Filter: 91330
                                                   Buffers: shared hit=3195 read=2414
                                             ->  Hash  (cost=8.29..8.29 rows=1 width=35) (actual time=0.014..0.014 rows=1 loops=3)
                                                   Buckets: 1024  Batches: 1  Memory Usage: 9kB
                                                   Buffers: shared hit=20
                                                   ->  Index Scan using uk_routes_origin_destination on routes r1_0  (cost=0.28..8.29 rows=1 width=35) (actual time=0.010..0.011 rows=1 loops=3)
                                                         Index Cond: ((origin_id = 12) AND (destination_id = 81))
                                                         Buffers: shared hit=20
                                       ->  Seq Scan on locations o1_0  (cost=0.00..3.20 rows=1 width=73) (actual time=0.002..0.004 rows=1 loops=12)
                                             Filter: (id = 12)
                                             Rows Removed by Filter: 95
                                             Buffers: shared hit=24
                                 ->  Seq Scan on locations d1_0  (cost=0.00..3.20 rows=1 width=73) (actual time=0.002..0.003 rows=1 loops=12)
                                       Filter: (id = 81)
                                       Rows Removed by Filter: 95
                                       Buffers: shared hit=24
                           ->  Index Scan using vehicles_pkey on vehicles v1_0  (cost=0.28..0.33 rows=1 width=65) (actual time=0.002..0.002 rows=1 loops=12)
                                 Index Cond: (id = te1_0.vehicle_id)
                                 Buffers: shared hit=38
                     ->  Index Scan using bus_operators_pkey on bus_operators o2_0  (cost=0.14..0.17 rows=1 width=132) (actual time=0.001..0.001 rows=1 loops=12)
                           Index Cond: (id = v1_0.operator_id)
                           Buffers: shared hit=26
 Planning:
   Buffers: shared hit=390
 Planning Time: 0.514 ms
 Execution Time: 6.883 ms
```

### Q2a — Tìm chuyến lọc điểm đi + điểm đến + ngày — count (app hiện tại)

```sql
select count(te1_0.id) from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00' and (false=true or r1_0.origin_id=12) and (false=true or r1_0.destination_id=81) and (false=true or (te1_0.departure_time>='2026-11-30 00:00:00' and te1_0.departure_time<'2026-12-01 00:00:00'))
```

```
 Finalize Aggregate  (cost=8921.08..8921.09 rows=1 width=8) (actual time=5.728..6.589 rows=1 loops=1)
   Buffers: shared hit=3569 read=2126
   ->  Gather  (cost=8920.87..8921.08 rows=2 width=8) (actual time=5.684..6.587 rows=3 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=3569 read=2126
         ->  Partial Aggregate  (cost=7920.87..7920.88 rows=1 width=8) (actual time=4.821..4.822 rows=1 loops=3)
               Buffers: shared hit=3569 read=2126
               ->  Hash Join  (cost=8.31..7920.86 rows=1 width=8) (actual time=2.222..4.820 rows=4 loops=3)
                     Hash Cond: (te1_0.route_id = r1_0.id)
                     Buffers: shared hit=3569 read=2126
                     ->  Parallel Seq Scan on trips te1_0  (cost=0.00..7910.67 rows=716 width=16) (actual time=1.279..4.756 rows=737 loops=3)
                           Filter: ((departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND (departure_time >= '2026-11-30 00:00:00'::timestamp without time zone) AND (departure_time < '2026-12-01 00:00:00'::timestamp without time zone) AND ((status)::text = 'SCHEDULED'::text))
                           Rows Removed by Filter: 91330
                           Buffers: shared hit=3483 read=2126
                     ->  Hash  (cost=8.29..8.29 rows=1 width=8) (actual time=0.013..0.013 rows=1 loops=3)
                           Buckets: 1024  Batches: 1  Memory Usage: 9kB
                           Buffers: shared hit=20
                           ->  Index Scan using uk_routes_origin_destination on routes r1_0  (cost=0.28..8.29 rows=1 width=8) (actual time=0.011..0.011 rows=1 loops=3)
                                 Index Cond: ((origin_id = 12) AND (destination_id = 81))
                                 Buffers: shared hit=20
 Planning:
   Buffers: shared hit=239
 Planning Time: 0.280 ms
 Execution Time: 6.624 ms
```

### Q3a — Tìm chuyến không lọc — trang (app hiện tại)

```sql
select te1_0.id,te1_0.arrival_time,te1_0.available_seats,te1_0.created_at,te1_0.departure_time,te1_0.price,te1_0.route_id,r1_0.id,r1_0.destination_id,d1_0.id,d1_0.address,d1_0.name,d1_0.province,r1_0.estimated_duration_minutes,r1_0.origin_id,o1_0.id,o1_0.address,o1_0.name,o1_0.province,r1_0.status,te1_0.status,te1_0.vehicle_id,v1_0.id,v1_0.created_at,v1_0.license_plate,v1_0.operator_id,o2_0.id,o2_0.address,o2_0.created_at,o2_0.email,o2_0.name,o2_0.phone,o2_0.status,v1_0.seat_capacity,v1_0.status,v1_0.vehicle_type from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id join locations o1_0 on o1_0.id=r1_0.origin_id join locations d1_0 on d1_0.id=r1_0.destination_id join vehicles v1_0 on v1_0.id=te1_0.vehicle_id join bus_operators o2_0 on o2_0.id=v1_0.operator_id where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00' and (true=true or o1_0.id=NULL) and (true=true or d1_0.id=NULL) and (true=true or (te1_0.departure_time>=NULL and te1_0.departure_time<NULL)) order by te1_0.departure_time,te1_0.id fetch first 20 rows only
```

```
 Limit  (cost=10817.14..10819.47 rows=20 width=445) (actual time=57.174..58.093 rows=20 loops=1)
   Buffers: shared hit=4018 read=1838
   ->  Gather Merge  (cost=10817.14..24865.48 rows=120406 width=445) (actual time=57.173..58.090 rows=20 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=4018 read=1838
         ->  Sort  (cost=9817.11..9967.62 rows=60203 width=445) (actual time=56.049..56.053 rows=17 loops=3)
               Sort Key: te1_0.departure_time, te1_0.id
               Sort Method: top-N heapsort  Memory: 37kB
               Buffers: shared hit=4018 read=1838
               Worker 0:  Sort Method: top-N heapsort  Memory: 36kB
               Worker 1:  Sort Method: top-N heapsort  Memory: 36kB
               ->  Hash Join  (cost=57.88..8215.13 rows=60203 width=445) (actual time=0.294..41.482 rows=64659 loops=3)
                     Hash Cond: (v1_0.operator_id = o2_0.id)
                     Buffers: shared hit=3930 read=1838
                     ->  Hash Join  (cost=55.93..8039.21 rows=60203 width=313) (actual time=0.260..34.187 rows=64659 loops=3)
                           Hash Cond: (te1_0.vehicle_id = v1_0.id)
                           Buffers: shared hit=3831 read=1838
                           ->  Hash Join  (cost=27.87..7852.28 rows=60203 width=248) (actual time=0.133..26.527 rows=64659 loops=3)
                                 Hash Cond: (r1_0.destination_id = d1_0.id)
                                 Buffers: shared hit=3801 read=1838
                                 ->  Hash Join  (cost=23.71..7683.11 rows=60203 width=175) (actual time=0.111..19.414 rows=64659 loops=3)
                                       Hash Cond: (r1_0.origin_id = o1_0.id)
                                       Buffers: shared hit=3795 read=1838
                                       ->  Hash Join  (cost=19.55..7513.94 rows=60203 width=102) (actual time=0.092..13.192 rows=64659 loops=3)
                                             Hash Cond: (te1_0.route_id = r1_0.id)
                                             Buffers: shared hit=3789 read=1838
                                             ->  Parallel Seq Scan on trips te1_0  (cost=0.00..7335.25 rows=60203 width=67) (actual time=0.008..6.868 rows=64659 loops=3)
                                                   Filter: ((departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND ((status)::text = 'SCHEDULED'::text))
                                                   Rows Removed by Filter: 27408
                                                   Buffers: shared hit=3771 read=1838
                                             ->  Hash  (cost=12.02..12.02 rows=602 width=35) (actual time=0.077..0.077 rows=602 loops=3)
                                                   Buckets: 1024  Batches: 1  Memory Usage: 50kB
                                                   Buffers: shared hit=18
                                                   ->  Seq Scan on routes r1_0  (cost=0.00..12.02 rows=602 width=35) (actual time=0.002..0.030 rows=602 loops=3)
                                                         Buffers: shared hit=18
                                       ->  Hash  (cost=2.96..2.96 rows=96 width=73) (actual time=0.014..0.014 rows=96 loops=3)
                                             Buckets: 1024  Batches: 1  Memory Usage: 18kB
                                             Buffers: shared hit=6
                                             ->  Seq Scan on locations o1_0  (cost=0.00..2.96 rows=96 width=73) (actual time=0.001..0.005 rows=96 loops=3)
                                                   Buffers: shared hit=6
                                 ->  Hash  (cost=2.96..2.96 rows=96 width=73) (actual time=0.017..0.017 rows=96 loops=3)
                                       Buckets: 1024  Batches: 1  Memory Usage: 18kB
                                       Buffers: shared hit=6
                                       ->  Seq Scan on locations d1_0  (cost=0.00..2.96 rows=96 width=73) (actual time=0.002..0.007 rows=96 loops=3)
                                             Buffers: shared hit=6
                           ->  Hash  (cost=18.03..18.03 rows=803 width=65) (actual time=0.120..0.121 rows=803 loops=3)
                                 Buckets: 1024  Batches: 1  Memory Usage: 91kB
                                 Buffers: shared hit=30
                                 ->  Seq Scan on vehicles v1_0  (cost=0.00..18.03 rows=803 width=65) (actual time=0.003..0.046 rows=803 loops=3)
                                       Buffers: shared hit=30
                     ->  Hash  (cost=1.42..1.42 rows=42 width=132) (actual time=0.013..0.014 rows=42 loops=3)
                           Buckets: 1024  Batches: 1  Memory Usage: 15kB
                           Buffers: shared hit=3
                           ->  Seq Scan on bus_operators o2_0  (cost=0.00..1.42 rows=42 width=132) (actual time=0.003..0.006 rows=42 loops=3)
                                 Buffers: shared hit=3
 Planning:
   Buffers: shared hit=393
 Planning Time: 0.820 ms
 Execution Time: 58.188 ms
```

### Q4a — Tìm chuyến không lọc — count (app hiện tại)

```sql
select count(te1_0.id) from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00' and (true=true or r1_0.origin_id=NULL) and (true=true or r1_0.destination_id=NULL) and (true=true or (te1_0.departure_time>=NULL and te1_0.departure_time<NULL))
```

```
 Finalize Aggregate  (cost=8664.66..8664.67 rows=1 width=8) (actual time=13.357..14.472 rows=1 loops=1)
   Buffers: shared hit=4201 read=1550
   ->  Gather  (cost=8664.45..8664.66 rows=2 width=8) (actual time=13.317..14.470 rows=3 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=4201 read=1550
         ->  Partial Aggregate  (cost=7664.45..7664.46 rows=1 width=8) (actual time=12.516..12.517 rows=1 loops=3)
               Buffers: shared hit=4201 read=1550
               ->  Hash Join  (cost=19.55..7513.94 rows=60203 width=8) (actual time=0.093..10.696 rows=64659 loops=3)
                     Hash Cond: (te1_0.route_id = r1_0.id)
                     Buffers: shared hit=4201 read=1550
                     ->  Parallel Seq Scan on trips te1_0  (cost=0.00..7335.25 rows=60203 width=16) (actual time=0.009..6.091 rows=64659 loops=3)
                           Filter: ((departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND ((status)::text = 'SCHEDULED'::text))
                           Rows Removed by Filter: 27408
                           Buffers: shared hit=4059 read=1550
                     ->  Hash  (cost=12.02..12.02 rows=602 width=8) (actual time=0.057..0.058 rows=602 loops=3)
                           Buckets: 1024  Batches: 1  Memory Usage: 32kB
                           Buffers: shared hit=18
                           ->  Seq Scan on routes r1_0  (cost=0.00..12.02 rows=602 width=8) (actual time=0.003..0.027 rows=602 loops=3)
                                 Buffers: shared hit=18
 Planning:
   Buffers: shared hit=225
 Planning Time: 0.249 ms
 Execution Time: 14.495 ms
```

### Q1b — Tìm chuyến lọc điểm đi + điểm đến + ngày — trang (dạng động Task 2)

```sql
select te1_0.id,te1_0.arrival_time,te1_0.available_seats,te1_0.created_at,te1_0.departure_time,te1_0.price,te1_0.route_id,r1_0.id,r1_0.destination_id,d1_0.id,d1_0.address,d1_0.name,d1_0.province,r1_0.estimated_duration_minutes,r1_0.origin_id,o1_0.id,o1_0.address,o1_0.name,o1_0.province,r1_0.status,te1_0.status,te1_0.vehicle_id,v1_0.id,v1_0.created_at,v1_0.license_plate,v1_0.operator_id,o2_0.id,o2_0.address,o2_0.created_at,o2_0.email,o2_0.name,o2_0.phone,o2_0.status,v1_0.seat_capacity,v1_0.status,v1_0.vehicle_type from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id join locations o1_0 on o1_0.id=r1_0.origin_id join locations d1_0 on d1_0.id=r1_0.destination_id join vehicles v1_0 on v1_0.id=te1_0.vehicle_id join bus_operators o2_0 on o2_0.id=v1_0.operator_id where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00' and r1_0.origin_id=12 and r1_0.destination_id=81 and te1_0.departure_time>='2026-11-30 00:00:00' and te1_0.departure_time<'2026-12-01 00:00:00' order by te1_0.departure_time,te1_0.id fetch first 20 rows only
```

```
 Limit  (cost=8927.82..8928.06 rows=2 width=445) (actual time=5.847..6.833 rows=12 loops=1)
   Buffers: shared hit=4605 read=1262
   ->  Gather Merge  (cost=8927.82..8928.06 rows=2 width=445) (actual time=5.846..6.831 rows=12 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=4605 read=1262
         ->  Sort  (cost=7927.80..7927.80 rows=1 width=445) (actual time=4.770..4.771 rows=4 loops=3)
               Sort Key: te1_0.departure_time, te1_0.id
               Sort Method: quicksort  Memory: 27kB
               Buffers: shared hit=4605 read=1262
               Worker 0:  Sort Method: quicksort  Memory: 27kB
               Worker 1:  Sort Method: quicksort  Memory: 26kB
               ->  Nested Loop  (cost=8.72..7927.79 rows=1 width=445) (actual time=2.208..4.756 rows=4 loops=3)
                     Buffers: shared hit=4575 read=1262
                     ->  Nested Loop  (cost=8.58..7927.61 rows=1 width=313) (actual time=2.203..4.749 rows=4 loops=3)
                           Buffers: shared hit=4549 read=1262
                           ->  Nested Loop  (cost=8.31..7927.28 rows=1 width=248) (actual time=2.195..4.737 rows=4 loops=3)
                                 Buffers: shared hit=4511 read=1262
                                 ->  Nested Loop  (cost=8.31..7924.07 rows=1 width=175) (actual time=2.192..4.724 rows=4 loops=3)
                                       Buffers: shared hit=4487 read=1262
                                       ->  Hash Join  (cost=8.31..7920.86 rows=1 width=102) (actual time=2.185..4.706 rows=4 loops=3)
                                             Hash Cond: (te1_0.route_id = r1_0.id)
                                             Buffers: shared hit=4463 read=1262
                                             ->  Parallel Seq Scan on trips te1_0  (cost=0.00..7910.67 rows=716 width=67) (actual time=1.223..4.636 rows=737 loops=3)
                                                   Filter: ((departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND (departure_time >= '2026-11-30 00:00:00'::timestamp without time zone) AND (departure_time < '2026-12-01 00:00:00'::timestamp without time zone) AND ((status)::text = 'SCHEDULED'::text))
                                                   Rows Removed by Filter: 91330
                                                   Buffers: shared hit=4347 read=1262
                                             ->  Hash  (cost=8.29..8.29 rows=1 width=35) (actual time=0.014..0.014 rows=1 loops=3)
                                                   Buckets: 1024  Batches: 1  Memory Usage: 9kB
                                                   Buffers: shared hit=20
                                                   ->  Index Scan using uk_routes_origin_destination on routes r1_0  (cost=0.28..8.29 rows=1 width=35) (actual time=0.011..0.011 rows=1 loops=3)
                                                         Index Cond: ((origin_id = 12) AND (destination_id = 81))
                                                         Buffers: shared hit=20
                                       ->  Seq Scan on locations o1_0  (cost=0.00..3.20 rows=1 width=73) (actual time=0.002..0.004 rows=1 loops=12)
                                             Filter: (id = 12)
                                             Rows Removed by Filter: 95
                                             Buffers: shared hit=24
                                 ->  Seq Scan on locations d1_0  (cost=0.00..3.20 rows=1 width=73) (actual time=0.002..0.003 rows=1 loops=12)
                                       Filter: (id = 81)
                                       Rows Removed by Filter: 95
                                       Buffers: shared hit=24
                           ->  Index Scan using vehicles_pkey on vehicles v1_0  (cost=0.28..0.33 rows=1 width=65) (actual time=0.002..0.002 rows=1 loops=12)
                                 Index Cond: (id = te1_0.vehicle_id)
                                 Buffers: shared hit=38
                     ->  Index Scan using bus_operators_pkey on bus_operators o2_0  (cost=0.14..0.17 rows=1 width=132) (actual time=0.001..0.001 rows=1 loops=12)
                           Index Cond: (id = v1_0.operator_id)
                           Buffers: shared hit=26
 Planning:
   Buffers: shared hit=390
 Planning Time: 0.511 ms
 Execution Time: 6.910 ms
```

### Q2b — Tìm chuyến lọc điểm đi + điểm đến + ngày — count (dạng động Task 2)

```sql
select count(te1_0.id) from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00' and r1_0.origin_id=12 and r1_0.destination_id=81 and te1_0.departure_time>='2026-11-30 00:00:00' and te1_0.departure_time<'2026-12-01 00:00:00'
```

```
 Finalize Aggregate  (cost=8921.08..8921.09 rows=1 width=8) (actual time=5.757..6.648 rows=1 loops=1)
   Buffers: shared hit=4721 read=974
   ->  Gather  (cost=8920.87..8921.08 rows=2 width=8) (actual time=5.723..6.646 rows=3 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=4721 read=974
         ->  Partial Aggregate  (cost=7920.87..7920.88 rows=1 width=8) (actual time=4.871..4.872 rows=1 loops=3)
               Buffers: shared hit=4721 read=974
               ->  Hash Join  (cost=8.31..7920.86 rows=1 width=8) (actual time=2.264..4.870 rows=4 loops=3)
                     Hash Cond: (te1_0.route_id = r1_0.id)
                     Buffers: shared hit=4721 read=974
                     ->  Parallel Seq Scan on trips te1_0  (cost=0.00..7910.67 rows=716 width=16) (actual time=1.312..4.811 rows=737 loops=3)
                           Filter: ((departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND (departure_time >= '2026-11-30 00:00:00'::timestamp without time zone) AND (departure_time < '2026-12-01 00:00:00'::timestamp without time zone) AND ((status)::text = 'SCHEDULED'::text))
                           Rows Removed by Filter: 91330
                           Buffers: shared hit=4635 read=974
                     ->  Hash  (cost=8.29..8.29 rows=1 width=8) (actual time=0.012..0.013 rows=1 loops=3)
                           Buckets: 1024  Batches: 1  Memory Usage: 9kB
                           Buffers: shared hit=20
                           ->  Index Scan using uk_routes_origin_destination on routes r1_0  (cost=0.28..8.29 rows=1 width=8) (actual time=0.010..0.011 rows=1 loops=3)
                                 Index Cond: ((origin_id = 12) AND (destination_id = 81))
                                 Buffers: shared hit=20
 Planning:
   Buffers: shared hit=239
 Planning Time: 0.268 ms
 Execution Time: 6.682 ms
```

### Q3b — Tìm chuyến không lọc — trang (dạng động Task 2)

```sql
select te1_0.id,te1_0.arrival_time,te1_0.available_seats,te1_0.created_at,te1_0.departure_time,te1_0.price,te1_0.route_id,r1_0.id,r1_0.destination_id,d1_0.id,d1_0.address,d1_0.name,d1_0.province,r1_0.estimated_duration_minutes,r1_0.origin_id,o1_0.id,o1_0.address,o1_0.name,o1_0.province,r1_0.status,te1_0.status,te1_0.vehicle_id,v1_0.id,v1_0.created_at,v1_0.license_plate,v1_0.operator_id,o2_0.id,o2_0.address,o2_0.created_at,o2_0.email,o2_0.name,o2_0.phone,o2_0.status,v1_0.seat_capacity,v1_0.status,v1_0.vehicle_type from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id join locations o1_0 on o1_0.id=r1_0.origin_id join locations d1_0 on d1_0.id=r1_0.destination_id join vehicles v1_0 on v1_0.id=te1_0.vehicle_id join bus_operators o2_0 on o2_0.id=v1_0.operator_id where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00' order by te1_0.departure_time,te1_0.id fetch first 20 rows only
```

```
 Limit  (cost=10817.14..10819.47 rows=20 width=445) (actual time=57.877..58.871 rows=20 loops=1)
   Buffers: shared hit=5170 read=686
   ->  Gather Merge  (cost=10817.14..24865.48 rows=120406 width=445) (actual time=57.876..58.869 rows=20 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=5170 read=686
         ->  Sort  (cost=9817.11..9967.62 rows=60203 width=445) (actual time=56.696..56.699 rows=19 loops=3)
               Sort Key: te1_0.departure_time, te1_0.id
               Sort Method: top-N heapsort  Memory: 37kB
               Buffers: shared hit=5170 read=686
               Worker 0:  Sort Method: top-N heapsort  Memory: 36kB
               Worker 1:  Sort Method: top-N heapsort  Memory: 36kB
               ->  Hash Join  (cost=57.88..8215.13 rows=60203 width=445) (actual time=0.336..41.511 rows=64659 loops=3)
                     Hash Cond: (v1_0.operator_id = o2_0.id)
                     Buffers: shared hit=5082 read=686
                     ->  Hash Join  (cost=55.93..8039.21 rows=60203 width=313) (actual time=0.295..33.916 rows=64659 loops=3)
                           Hash Cond: (te1_0.vehicle_id = v1_0.id)
                           Buffers: shared hit=4983 read=686
                           ->  Hash Join  (cost=27.87..7852.28 rows=60203 width=248) (actual time=0.150..26.293 rows=64659 loops=3)
                                 Hash Cond: (r1_0.destination_id = d1_0.id)
                                 Buffers: shared hit=4953 read=686
                                 ->  Hash Join  (cost=23.71..7683.11 rows=60203 width=175) (actual time=0.125..19.329 rows=64659 loops=3)
                                       Hash Cond: (r1_0.origin_id = o1_0.id)
                                       Buffers: shared hit=4947 read=686
                                       ->  Hash Join  (cost=19.55..7513.94 rows=60203 width=102) (actual time=0.098..13.136 rows=64659 loops=3)
                                             Hash Cond: (te1_0.route_id = r1_0.id)
                                             Buffers: shared hit=4941 read=686
                                             ->  Parallel Seq Scan on trips te1_0  (cost=0.00..7335.25 rows=60203 width=67) (actual time=0.009..6.837 rows=64659 loops=3)
                                                   Filter: ((departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND ((status)::text = 'SCHEDULED'::text))
                                                   Rows Removed by Filter: 27408
                                                   Buffers: shared hit=4923 read=686
                                             ->  Hash  (cost=12.02..12.02 rows=602 width=35) (actual time=0.080..0.080 rows=602 loops=3)
                                                   Buckets: 1024  Batches: 1  Memory Usage: 50kB
                                                   Buffers: shared hit=18
                                                   ->  Seq Scan on routes r1_0  (cost=0.00..12.02 rows=602 width=35) (actual time=0.003..0.032 rows=602 loops=3)
                                                         Buffers: shared hit=18
                                       ->  Hash  (cost=2.96..2.96 rows=96 width=73) (actual time=0.019..0.019 rows=96 loops=3)
                                             Buckets: 1024  Batches: 1  Memory Usage: 18kB
                                             Buffers: shared hit=6
                                             ->  Seq Scan on locations o1_0  (cost=0.00..2.96 rows=96 width=73) (actual time=0.001..0.007 rows=96 loops=3)
                                                   Buffers: shared hit=6
                                 ->  Hash  (cost=2.96..2.96 rows=96 width=73) (actual time=0.018..0.018 rows=96 loops=3)
                                       Buckets: 1024  Batches: 1  Memory Usage: 18kB
                                       Buffers: shared hit=6
                                       ->  Seq Scan on locations d1_0  (cost=0.00..2.96 rows=96 width=73) (actual time=0.003..0.007 rows=96 loops=3)
                                             Buffers: shared hit=6
                           ->  Hash  (cost=18.03..18.03 rows=803 width=65) (actual time=0.138..0.139 rows=803 loops=3)
                                 Buckets: 1024  Batches: 1  Memory Usage: 91kB
                                 Buffers: shared hit=30
                                 ->  Seq Scan on vehicles v1_0  (cost=0.00..18.03 rows=803 width=65) (actual time=0.003..0.049 rows=803 loops=3)
                                       Buffers: shared hit=30
                     ->  Hash  (cost=1.42..1.42 rows=42 width=132) (actual time=0.014..0.014 rows=42 loops=3)
                           Buckets: 1024  Batches: 1  Memory Usage: 15kB
                           Buffers: shared hit=3
                           ->  Seq Scan on bus_operators o2_0  (cost=0.00..1.42 rows=42 width=132) (actual time=0.004..0.006 rows=42 loops=3)
                                 Buffers: shared hit=3
 Planning:
   Buffers: shared hit=393
 Planning Time: 0.845 ms
 Execution Time: 58.959 ms
```

### Q4b — Tìm chuyến không lọc — count (dạng động Task 2)

```sql
select count(te1_0.id) from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00'
```

```
 Finalize Aggregate  (cost=8664.66..8664.67 rows=1 width=8) (actual time=13.464..14.510 rows=1 loops=1)
   Buffers: shared hit=5343 read=408
   ->  Gather  (cost=8664.45..8664.66 rows=2 width=8) (actual time=13.427..14.508 rows=3 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=5343 read=408
         ->  Partial Aggregate  (cost=7664.45..7664.46 rows=1 width=8) (actual time=12.588..12.589 rows=1 loops=3)
               Buffers: shared hit=5343 read=408
               ->  Hash Join  (cost=19.55..7513.94 rows=60203 width=8) (actual time=0.095..10.686 rows=64659 loops=3)
                     Hash Cond: (te1_0.route_id = r1_0.id)
                     Buffers: shared hit=5343 read=408
                     ->  Parallel Seq Scan on trips te1_0  (cost=0.00..7335.25 rows=60203 width=16) (actual time=0.010..6.092 rows=64659 loops=3)
                           Filter: ((departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND ((status)::text = 'SCHEDULED'::text))
                           Rows Removed by Filter: 27408
                           Buffers: shared hit=5201 read=408
                     ->  Hash  (cost=12.02..12.02 rows=602 width=8) (actual time=0.058..0.058 rows=602 loops=3)
                           Buckets: 1024  Batches: 1  Memory Usage: 32kB
                           Buffers: shared hit=18
                           ->  Seq Scan on routes r1_0  (cost=0.00..12.02 rows=602 width=8) (actual time=0.003..0.027 rows=602 loops=3)
                                 Buffers: shared hit=18
 Planning:
   Buffers: shared hit=225
 Planning Time: 0.260 ms
 Execution Time: 14.555 ms
```

### Q5 — Lịch sử booking của user — trang

```sql
select be1_0.id,be1_0.booked_at,be1_0.booking_code,be1_0.passenger_name,be1_0.passenger_phone,be1_0.quantity,be1_0.status,be1_0.total_amount,be1_0.trip_id,be1_0.unit_price,be1_0.user_id from bookings be1_0 where be1_0.user_id=50 order by be1_0.booked_at desc,be1_0.id desc fetch first 20 rows only
```

```
 Limit  (cost=23898.45..23900.78 rows=20 width=103) (actual time=12.413..13.213 rows=20 loops=1)
   Buffers: shared hit=1430 read=16183
   ->  Gather Merge  (cost=23898.45..24025.16 rows=1086 width=103) (actual time=12.412..13.211 rows=20 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=1430 read=16183
         ->  Sort  (cost=22898.42..22899.78 rows=543 width=103) (actual time=11.643..11.644 rows=14 loops=3)
               Sort Key: booked_at DESC, id DESC
               Sort Method: top-N heapsort  Memory: 30kB
               Buffers: shared hit=1430 read=16183
               Worker 0:  Sort Method: top-N heapsort  Memory: 28kB
               Worker 1:  Sort Method: top-N heapsort  Memory: 30kB
               ->  Parallel Seq Scan on bookings be1_0  (cost=0.00..22883.97 rows=543 width=103) (actual time=0.666..11.583 rows=382 loops=3)
                     Filter: (user_id = 50)
                     Rows Removed by Filter: 342465
                     Buffers: shared hit=1344 read=16183
 Planning:
   Buffers: shared hit=168
 Planning Time: 0.180 ms
 Execution Time: 13.247 ms
```

### Q5c — Lịch sử booking của user — count

```sql
select count(*) from bookings be1_0 where be1_0.user_id=50
```

```
 Finalize Aggregate  (cost=23885.55..23885.56 rows=1 width=8) (actual time=12.327..13.143 rows=1 loops=1)
   Buffers: shared hit=1632 read=15895
   ->  Gather  (cost=23885.33..23885.54 rows=2 width=8) (actual time=12.287..13.140 rows=3 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=1632 read=15895
         ->  Partial Aggregate  (cost=22885.33..22885.34 rows=1 width=8) (actual time=11.536..11.537 rows=1 loops=3)
               Buffers: shared hit=1632 read=15895
               ->  Parallel Seq Scan on bookings be1_0  (cost=0.00..22883.97 rows=543 width=0) (actual time=0.663..11.525 rows=382 loops=3)
                     Filter: (user_id = 50)
                     Rows Removed by Filter: 342465
                     Buffers: shared hit=1632 read=15895
 Planning:
   Buffers: shared hit=80
 Planning Time: 0.103 ms
 Execution Time: 13.175 ms
```

### Q6 — countSeats của một chuyến

```sql
select coalesce(sum(be1_0.quantity),0) from bookings be1_0 where be1_0.trip_id=29856 and be1_0.status='CONFIRMED'
```

```
 Finalize Aggregate  (cost=24955.59..24955.60 rows=1 width=8) (actual time=17.884..18.749 rows=1 loops=1)
   Buffers: shared hit=1920 read=15607
   ->  Gather  (cost=24955.38..24955.59 rows=2 width=8) (actual time=17.840..18.746 rows=3 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=1920 read=15607
         ->  Partial Aggregate  (cost=23955.38..23955.39 rows=1 width=8) (actual time=17.028..17.028 rows=1 loops=3)
               Buffers: shared hit=1920 read=15607
               ->  Parallel Seq Scan on bookings be1_0  (cost=0.00..23955.37 rows=4 width=4) (actual time=2.383..17.024 rows=9 loops=3)
                     Filter: ((trip_id = 29856) AND ((status)::text = 'CONFIRMED'::text))
                     Rows Removed by Filter: 342837
                     Buffers: shared hit=1920 read=15607
 Planning:
   Buffers: shared hit=94
 Planning Time: 0.137 ms
 Execution Time: 18.769 ms
```

### X1 — Vehicle hasAnyTrips (xe không có chuyến)

```sql
SELECT EXISTS (SELECT 1 FROM trips WHERE vehicle_id = 455)
```

```
 Result  (cost=30.41..30.42 rows=1 width=1) (actual time=9.069..9.069 rows=1 loops=1)
   Buffers: shared hit=5309 read=300
   InitPlan 1 (returns $0)
     ->  Seq Scan on trips  (cost=0.00..9061.50 rows=298 width=0) (actual time=9.067..9.067 rows=0 loops=1)
           Filter: (vehicle_id = 455)
           Rows Removed by Filter: 276200
           Buffers: shared hit=5309 read=300
 Planning:
   Buffers: shared hit=60
 Planning Time: 0.087 ms
 Execution Time: 9.083 ms
```

### X2 — Vehicle hasOperationalTrips (xe không có chuyến)

```sql
SELECT EXISTS (SELECT 1 FROM trips WHERE vehicle_id = 455 AND status IN ('SCHEDULED', 'IN_PROGRESS'))
```

```
 Result  (cost=45.15..45.16 rows=1 width=1) (actual time=15.345..15.346 rows=1 loops=1)
   Buffers: shared hit=5405 read=204
   InitPlan 1 (returns $0)
     ->  Seq Scan on trips  (cost=0.00..9752.00 rows=216 width=0) (actual time=15.344..15.344 rows=0 loops=1)
           Filter: (((status)::text = ANY ('{SCHEDULED,IN_PROGRESS}'::text[])) AND (vehicle_id = 455))
           Rows Removed by Filter: 276200
           Buffers: shared hit=5405 read=204
 Planning:
   Buffers: shared hit=121
 Planning Time: 0.140 ms
 Execution Time: 15.353 ms
```

### X3 — Operator hasOperationalDependencies (nhà xe không có xe hoạt động)

```sql
SELECT EXISTS (SELECT 1 FROM vehicles vehicle WHERE vehicle.operator_id = 22 AND vehicle.status IN ('ACTIVE', 'MAINTENANCE')) OR EXISTS (SELECT 1 FROM trips trip JOIN vehicles vehicle ON vehicle.id = trip.vehicle_id WHERE vehicle.operator_id = 22 AND trip.status IN ('SCHEDULED', 'IN_PROGRESS'))
```

```
 Result  (cost=68.39..68.40 rows=1 width=1) (actual time=0.058..0.058 rows=1 loops=1)
   Buffers: shared hit=20
   InitPlan 1 (returns $0)
     ->  Seq Scan on vehicles vehicle  (cost=0.00..22.05 rows=1 width=0) (actual time=0.040..0.040 rows=0 loops=1)
           Filter: (((status)::text = ANY ('{ACTIVE,MAINTENANCE}'::text[])) AND (operator_id = 22))
           Rows Removed by Filter: 803
           Buffers: shared hit=10
   InitPlan 2 (returns $1)
     ->  Nested Loop  (cost=0.00..11587.01 rows=250 width=0) (actual time=0.017..0.017 rows=0 loops=1)
           Join Filter: (vehicle_1.id = trip.vehicle_id)
           Buffers: shared hit=10
           ->  Seq Scan on vehicles vehicle_1  (cost=0.00..20.04 rows=1 width=8) (actual time=0.017..0.017 rows=0 loops=1)
                 Filter: (operator_id = 22)
                 Rows Removed by Filter: 803
                 Buffers: shared hit=10
           ->  Seq Scan on trips trip  (cost=0.00..9061.50 rows=200438 width=8) (never executed)
                 Filter: ((status)::text = ANY ('{SCHEDULED,IN_PROGRESS}'::text[]))
 Planning:
   Buffers: shared hit=274
 Planning Time: 0.283 ms
 Execution Time: 0.070 ms
```

### X4 — Admin route search lọc destination_id

```sql
select re1_0.id,re1_0.destination_id,d1_0.id,d1_0.address,d1_0.name,d1_0.province,re1_0.estimated_duration_minutes,re1_0.origin_id,o1_0.id,o1_0.address,o1_0.name,o1_0.province,re1_0.status from routes re1_0 join locations o1_0 on o1_0.id=re1_0.origin_id join locations d1_0 on d1_0.id=re1_0.destination_id where (NULL is null or re1_0.origin_id=NULL) and (7 is null or re1_0.destination_id=7) and (NULL is null or re1_0.status=NULL) order by lower(o1_0.province),lower(o1_0.name),lower(d1_0.province),lower(d1_0.name),re1_0.id
```

```
 Sort  (cost=21.15..21.21 rows=22 width=309) (actual time=0.111..0.112 rows=22 loops=1)
   Sort Key: (lower((o1_0.province)::text)), (lower((o1_0.name)::text)), (lower((d1_0.province)::text)), (lower((d1_0.name)::text)), re1_0.id
   Sort Method: quicksort  Memory: 31kB
   Buffers: shared hit=16
   ->  Nested Loop  (cost=13.80..20.66 rows=22 width=309) (actual time=0.050..0.072 rows=22 loops=1)
         Buffers: shared hit=10
         ->  Seq Scan on locations d1_0  (cost=0.00..3.20 rows=1 width=73) (actual time=0.002..0.004 rows=1 loops=1)
               Filter: (id = 7)
               Rows Removed by Filter: 95
               Buffers: shared hit=2
         ->  Hash Join  (cost=13.80..17.02 rows=22 width=108) (actual time=0.028..0.036 rows=22 loops=1)
               Hash Cond: (o1_0.id = re1_0.origin_id)
               Buffers: shared hit=8
               ->  Seq Scan on locations o1_0  (cost=0.00..2.96 rows=96 width=73) (actual time=0.001..0.003 rows=96 loops=1)
                     Buffers: shared hit=2
               ->  Hash  (cost=13.53..13.53 rows=22 width=35) (actual time=0.022..0.022 rows=22 loops=1)
                     Buckets: 1024  Batches: 1  Memory Usage: 10kB
                     Buffers: shared hit=6
                     ->  Seq Scan on routes re1_0  (cost=0.00..13.53 rows=22 width=35) (actual time=0.001..0.016 rows=22 loops=1)
                           Filter: (destination_id = 7)
                           Rows Removed by Filter: 580
                           Buffers: shared hit=6
 Planning:
   Buffers: shared hit=197
 Planning Time: 0.260 ms
 Execution Time: 0.142 ms
```

## Sau V17

Đã tạo cả 6 ứng viên, `ANALYZE trips, routes, bookings`, đo lại; sau đó bỏ `idx_routes_destination_id` và đo lần cuối. Plan dưới đây là lần cuối (5 index của V17).

### Q1a — Tìm chuyến lọc điểm đi + điểm đến + ngày — trang (app hiện tại)

```
 Limit  (cost=32.76..32.77 rows=3 width=445) (actual time=0.098..0.100 rows=12 loops=1)
   Buffers: shared hit=89
   ->  Sort  (cost=32.76..32.77 rows=3 width=445) (actual time=0.098..0.099 rows=12 loops=1)
         Sort Key: te1_0.departure_time, te1_0.id
         Sort Method: quicksort  Memory: 31kB
         Buffers: shared hit=89
         ->  Nested Loop  (cost=1.11..32.73 rows=3 width=445) (actual time=0.037..0.082 rows=12 loops=1)
               Buffers: shared hit=83
               ->  Nested Loop  (cost=0.97..32.22 rows=3 width=313) (actual time=0.034..0.074 rows=12 loops=1)
                     Buffers: shared hit=59
                     ->  Nested Loop  (cost=0.70..31.23 rows=3 width=248) (actual time=0.030..0.063 rows=12 loops=1)
                           Buffers: shared hit=23
                           ->  Nested Loop  (cost=0.28..14.71 rows=1 width=181) (actual time=0.021..0.024 rows=1 loops=1)
                                 Buffers: shared hit=10
                                 ->  Nested Loop  (cost=0.28..11.50 rows=1 width=108) (actual time=0.017..0.020 rows=1 loops=1)
                                       Buffers: shared hit=8
                                       ->  Index Scan using uk_routes_origin_destination on routes r1_0  (cost=0.28..8.29 rows=1 width=35) (actual time=0.008..0.009 rows=1 loops=1)
                                             Index Cond: ((origin_id = 12) AND (destination_id = 81))
                                             Buffers: shared hit=6
                                       ->  Seq Scan on locations o1_0  (cost=0.00..3.20 rows=1 width=73) (actual time=0.008..0.010 rows=1 loops=1)
                                             Filter: (id = 12)
                                             Rows Removed by Filter: 95
                                             Buffers: shared hit=2
                                 ->  Seq Scan on locations d1_0  (cost=0.00..3.20 rows=1 width=73) (actual time=0.004..0.004 rows=1 loops=1)
                                       Filter: (id = 81)
                                       Rows Removed by Filter: 95
                                       Buffers: shared hit=2
                           ->  Index Scan using idx_trips_route_departure on trips te1_0  (cost=0.42..16.49 rows=3 width=67) (actual time=0.009..0.036 rows=12 loops=1)
                                 Index Cond: ((route_id = r1_0.id) AND (departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND (departure_time >= '2026-11-30 00:00:00'::timestamp without time zone) AND (departure_time < '2026-12-01 00:00:00'::timestamp without time zone))
                                 Buffers: shared hit=13
                     ->  Index Scan using vehicles_pkey on vehicles v1_0  (cost=0.28..0.33 rows=1 width=65) (actual time=0.001..0.001 rows=1 loops=12)
                           Index Cond: (id = te1_0.vehicle_id)
                           Buffers: shared hit=36
               ->  Index Scan using bus_operators_pkey on bus_operators o2_0  (cost=0.14..0.17 rows=1 width=132) (actual time=0.000..0.000 rows=1 loops=12)
                     Index Cond: (id = v1_0.operator_id)
                     Buffers: shared hit=24
 Planning:
   Buffers: shared hit=446
 Planning Time: 0.710 ms
 Execution Time: 0.145 ms
```

### Q2a — Tìm chuyến lọc điểm đi + điểm đến + ngày — count (app hiện tại)

```
 Aggregate  (cost=24.82..24.83 rows=1 width=8) (actual time=0.051..0.052 rows=1 loops=1)
   Buffers: shared hit=19
   ->  Nested Loop  (cost=0.70..24.81 rows=3 width=8) (actual time=0.022..0.049 rows=12 loops=1)
         Buffers: shared hit=19
         ->  Index Scan using uk_routes_origin_destination on routes r1_0  (cost=0.28..8.29 rows=1 width=8) (actual time=0.011..0.011 rows=1 loops=1)
               Index Cond: ((origin_id = 12) AND (destination_id = 81))
               Buffers: shared hit=6
         ->  Index Scan using idx_trips_route_departure on trips te1_0  (cost=0.42..16.49 rows=3 width=16) (actual time=0.010..0.036 rows=12 loops=1)
               Index Cond: ((route_id = r1_0.id) AND (departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND (departure_time >= '2026-11-30 00:00:00'::timestamp without time zone) AND (departure_time < '2026-12-01 00:00:00'::timestamp without time zone))
               Buffers: shared hit=13
 Planning:
   Buffers: shared hit=299
 Planning Time: 0.369 ms
 Execution Time: 0.072 ms
```

### Q3a — Tìm chuyến không lọc — trang (app hiện tại)

```
 Limit  (cost=1.45..7.64 rows=20 width=445) (actual time=0.033..0.123 rows=20 loops=1)
   Buffers: shared hit=247
   ->  Nested Loop  (cost=1.45..45008.87 rows=145217 width=445) (actual time=0.033..0.122 rows=20 loops=1)
         Buffers: shared hit=247
         ->  Nested Loop  (cost=1.30..41420.87 rows=145217 width=313) (actual time=0.029..0.103 rows=20 loops=1)
               Buffers: shared hit=211
               ->  Nested Loop  (cost=1.01..37570.27 rows=145217 width=248) (actual time=0.025..0.079 rows=20 loops=1)
                     Buffers: shared hit=151
                     ->  Nested Loop  (cost=0.86..33944.95 rows=145217 width=175) (actual time=0.021..0.062 rows=20 loops=1)
                           Buffers: shared hit=111
                           ->  Nested Loop  (cost=0.71..30319.63 rows=145217 width=102) (actual time=0.017..0.049 rows=20 loops=1)
                                 Buffers: shared hit=81
                                 ->  Index Scan using idx_trips_departure_id on trips te1_0  (cost=0.42..26520.98 rows=145217 width=67) (actual time=0.011..0.024 rows=20 loops=1)
                                       Index Cond: (departure_time > '2026-11-26 08:00:00'::timestamp without time zone)
                                       Buffers: shared hit=21
                                 ->  Memoize  (cost=0.29..0.30 rows=1 width=35) (actual time=0.001..0.001 rows=1 loops=20)
                                       Cache Key: te1_0.route_id
                                       Cache Mode: logical
                                       Hits: 0  Misses: 20  Evictions: 0  Overflows: 0  Memory Usage: 3kB
                                       Buffers: shared hit=60
                                       ->  Index Scan using routes_pkey on routes r1_0  (cost=0.28..0.29 rows=1 width=35) (actual time=0.001..0.001 rows=1 loops=20)
                                             Index Cond: (id = te1_0.route_id)
                                             Buffers: shared hit=60
                           ->  Memoize  (cost=0.15..0.20 rows=1 width=73) (actual time=0.001..0.001 rows=1 loops=20)
                                 Cache Key: r1_0.origin_id
                                 Cache Mode: logical
                                 Hits: 5  Misses: 15  Evictions: 0  Overflows: 0  Memory Usage: 3kB
                                 Buffers: shared hit=30
                                 ->  Index Scan using locations_pkey on locations o1_0  (cost=0.14..0.19 rows=1 width=73) (actual time=0.000..0.000 rows=1 loops=15)
                                       Index Cond: (id = r1_0.origin_id)
                                       Buffers: shared hit=30
                     ->  Memoize  (cost=0.15..0.20 rows=1 width=73) (actual time=0.001..0.001 rows=1 loops=20)
                           Cache Key: r1_0.destination_id
                           Cache Mode: logical
                           Hits: 0  Misses: 20  Evictions: 0  Overflows: 0  Memory Usage: 4kB
                           Buffers: shared hit=40
                           ->  Index Scan using locations_pkey on locations d1_0  (cost=0.14..0.19 rows=1 width=73) (actual time=0.000..0.000 rows=1 loops=20)
                                 Index Cond: (id = r1_0.destination_id)
                                 Buffers: shared hit=40
               ->  Memoize  (cost=0.29..0.30 rows=1 width=65) (actual time=0.001..0.001 rows=1 loops=20)
                     Cache Key: te1_0.vehicle_id
                     Cache Mode: logical
                     Hits: 0  Misses: 20  Evictions: 0  Overflows: 0  Memory Usage: 4kB
                     Buffers: shared hit=60
                     ->  Index Scan using vehicles_pkey on vehicles v1_0  (cost=0.28..0.29 rows=1 width=65) (actual time=0.001..0.001 rows=1 loops=20)
                           Index Cond: (id = te1_0.vehicle_id)
                           Buffers: shared hit=60
         ->  Memoize  (cost=0.15..0.18 rows=1 width=132) (actual time=0.001..0.001 rows=1 loops=20)
               Cache Key: v1_0.operator_id
               Cache Mode: logical
               Hits: 2  Misses: 18  Evictions: 0  Overflows: 0  Memory Usage: 5kB
               Buffers: shared hit=36
               ->  Index Scan using bus_operators_pkey on bus_operators o2_0  (cost=0.14..0.17 rows=1 width=132) (actual time=0.000..0.000 rows=1 loops=18)
                     Index Cond: (id = v1_0.operator_id)
                     Buffers: shared hit=36
 Planning:
   Buffers: shared hit=449
 Planning Time: 1.182 ms
 Execution Time: 0.204 ms
```

### Q4a — Tìm chuyến không lọc — count (app hiện tại)

```
 Finalize Aggregate  (cost=8666.23..8666.24 rows=1 width=8) (actual time=13.722..15.339 rows=1 loops=1)
   Buffers: shared hit=5751
   ->  Gather  (cost=8666.02..8666.23 rows=2 width=8) (actual time=13.664..15.331 rows=3 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=5751
         ->  Partial Aggregate  (cost=7666.02..7666.03 rows=1 width=8) (actual time=12.804..12.806 rows=1 loops=3)
               Buffers: shared hit=5751
               ->  Hash Join  (cost=19.55..7514.75 rows=60507 width=8) (actual time=0.091..11.054 rows=64659 loops=3)
                     Hash Cond: (te1_0.route_id = r1_0.id)
                     Buffers: shared hit=5751
                     ->  Parallel Seq Scan on trips te1_0  (cost=0.00..7335.25 rows=60507 width=16) (actual time=0.006..6.404 rows=64659 loops=3)
                           Filter: ((departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND ((status)::text = 'SCHEDULED'::text))
                           Rows Removed by Filter: 27408
                           Buffers: shared hit=5609
                     ->  Hash  (cost=12.02..12.02 rows=602 width=8) (actual time=0.059..0.060 rows=602 loops=3)
                           Buckets: 1024  Batches: 1  Memory Usage: 32kB
                           Buffers: shared hit=18
                           ->  Seq Scan on routes r1_0  (cost=0.00..12.02 rows=602 width=8) (actual time=0.003..0.028 rows=602 loops=3)
                                 Buffers: shared hit=18
 Planning:
   Buffers: shared hit=285
 Planning Time: 0.324 ms
 Execution Time: 15.365 ms
```

### Q1b — Tìm chuyến lọc điểm đi + điểm đến + ngày — trang (dạng động Task 2)

```
 Limit  (cost=32.76..32.77 rows=3 width=445) (actual time=0.092..0.093 rows=12 loops=1)
   Buffers: shared hit=89
   ->  Sort  (cost=32.76..32.77 rows=3 width=445) (actual time=0.092..0.092 rows=12 loops=1)
         Sort Key: te1_0.departure_time, te1_0.id
         Sort Method: quicksort  Memory: 31kB
         Buffers: shared hit=89
         ->  Nested Loop  (cost=1.11..32.73 rows=3 width=445) (actual time=0.037..0.079 rows=12 loops=1)
               Buffers: shared hit=83
               ->  Nested Loop  (cost=0.97..32.22 rows=3 width=313) (actual time=0.034..0.071 rows=12 loops=1)
                     Buffers: shared hit=59
                     ->  Nested Loop  (cost=0.70..31.23 rows=3 width=248) (actual time=0.030..0.060 rows=12 loops=1)
                           Buffers: shared hit=23
                           ->  Nested Loop  (cost=0.28..14.71 rows=1 width=181) (actual time=0.018..0.020 rows=1 loops=1)
                                 Buffers: shared hit=10
                                 ->  Nested Loop  (cost=0.28..11.50 rows=1 width=108) (actual time=0.015..0.017 rows=1 loops=1)
                                       Buffers: shared hit=8
                                       ->  Index Scan using uk_routes_origin_destination on routes r1_0  (cost=0.28..8.29 rows=1 width=35) (actual time=0.007..0.008 rows=1 loops=1)
                                             Index Cond: ((origin_id = 12) AND (destination_id = 81))
                                             Buffers: shared hit=6
                                       ->  Seq Scan on locations o1_0  (cost=0.00..3.20 rows=1 width=73) (actual time=0.007..0.008 rows=1 loops=1)
                                             Filter: (id = 12)
                                             Rows Removed by Filter: 95
                                             Buffers: shared hit=2
                                 ->  Seq Scan on locations d1_0  (cost=0.00..3.20 rows=1 width=73) (actual time=0.003..0.003 rows=1 loops=1)
                                       Filter: (id = 81)
                                       Rows Removed by Filter: 95
                                       Buffers: shared hit=2
                           ->  Index Scan using idx_trips_route_departure on trips te1_0  (cost=0.42..16.49 rows=3 width=67) (actual time=0.011..0.037 rows=12 loops=1)
                                 Index Cond: ((route_id = r1_0.id) AND (departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND (departure_time >= '2026-11-30 00:00:00'::timestamp without time zone) AND (departure_time < '2026-12-01 00:00:00'::timestamp without time zone))
                                 Buffers: shared hit=13
                     ->  Index Scan using vehicles_pkey on vehicles v1_0  (cost=0.28..0.33 rows=1 width=65) (actual time=0.001..0.001 rows=1 loops=12)
                           Index Cond: (id = te1_0.vehicle_id)
                           Buffers: shared hit=36
               ->  Index Scan using bus_operators_pkey on bus_operators o2_0  (cost=0.14..0.17 rows=1 width=132) (actual time=0.000..0.000 rows=1 loops=12)
                     Index Cond: (id = v1_0.operator_id)
                     Buffers: shared hit=24
 Planning:
   Buffers: shared hit=446
 Planning Time: 0.670 ms
 Execution Time: 0.135 ms
```

### Q2b — Tìm chuyến lọc điểm đi + điểm đến + ngày — count (dạng động Task 2)

```
 Aggregate  (cost=24.82..24.83 rows=1 width=8) (actual time=0.047..0.048 rows=1 loops=1)
   Buffers: shared hit=19
   ->  Nested Loop  (cost=0.70..24.81 rows=3 width=8) (actual time=0.019..0.044 rows=12 loops=1)
         Buffers: shared hit=19
         ->  Index Scan using uk_routes_origin_destination on routes r1_0  (cost=0.28..8.29 rows=1 width=8) (actual time=0.009..0.009 rows=1 loops=1)
               Index Cond: ((origin_id = 12) AND (destination_id = 81))
               Buffers: shared hit=6
         ->  Index Scan using idx_trips_route_departure on trips te1_0  (cost=0.42..16.49 rows=3 width=16) (actual time=0.008..0.033 rows=12 loops=1)
               Index Cond: ((route_id = r1_0.id) AND (departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND (departure_time >= '2026-11-30 00:00:00'::timestamp without time zone) AND (departure_time < '2026-12-01 00:00:00'::timestamp without time zone))
               Buffers: shared hit=13
 Planning:
   Buffers: shared hit=299
 Planning Time: 0.349 ms
 Execution Time: 0.071 ms
```

### Q3b — Tìm chuyến không lọc — trang (dạng động Task 2)

```
 Limit  (cost=1.45..7.64 rows=20 width=445) (actual time=0.036..0.152 rows=20 loops=1)
   Buffers: shared hit=247
   ->  Nested Loop  (cost=1.45..45008.87 rows=145217 width=445) (actual time=0.035..0.151 rows=20 loops=1)
         Buffers: shared hit=247
         ->  Nested Loop  (cost=1.30..41420.87 rows=145217 width=313) (actual time=0.032..0.120 rows=20 loops=1)
               Buffers: shared hit=211
               ->  Nested Loop  (cost=1.01..37570.27 rows=145217 width=248) (actual time=0.026..0.090 rows=20 loops=1)
                     Buffers: shared hit=151
                     ->  Nested Loop  (cost=0.86..33944.95 rows=145217 width=175) (actual time=0.021..0.071 rows=20 loops=1)
                           Buffers: shared hit=111
                           ->  Nested Loop  (cost=0.71..30319.63 rows=145217 width=102) (actual time=0.018..0.055 rows=20 loops=1)
                                 Buffers: shared hit=81
                                 ->  Index Scan using idx_trips_departure_id on trips te1_0  (cost=0.42..26520.98 rows=145217 width=67) (actual time=0.011..0.025 rows=20 loops=1)
                                       Index Cond: (departure_time > '2026-11-26 08:00:00'::timestamp without time zone)
                                       Buffers: shared hit=21
                                 ->  Memoize  (cost=0.29..0.30 rows=1 width=35) (actual time=0.001..0.001 rows=1 loops=20)
                                       Cache Key: te1_0.route_id
                                       Cache Mode: logical
                                       Hits: 0  Misses: 20  Evictions: 0  Overflows: 0  Memory Usage: 3kB
                                       Buffers: shared hit=60
                                       ->  Index Scan using routes_pkey on routes r1_0  (cost=0.28..0.29 rows=1 width=35) (actual time=0.001..0.001 rows=1 loops=20)
                                             Index Cond: (id = te1_0.route_id)
                                             Buffers: shared hit=60
                           ->  Memoize  (cost=0.15..0.20 rows=1 width=73) (actual time=0.001..0.001 rows=1 loops=20)
                                 Cache Key: r1_0.origin_id
                                 Cache Mode: logical
                                 Hits: 5  Misses: 15  Evictions: 0  Overflows: 0  Memory Usage: 3kB
                                 Buffers: shared hit=30
                                 ->  Index Scan using locations_pkey on locations o1_0  (cost=0.14..0.19 rows=1 width=73) (actual time=0.000..0.000 rows=1 loops=15)
                                       Index Cond: (id = r1_0.origin_id)
                                       Buffers: shared hit=30
                     ->  Memoize  (cost=0.15..0.20 rows=1 width=73) (actual time=0.001..0.001 rows=1 loops=20)
                           Cache Key: r1_0.destination_id
                           Cache Mode: logical
                           Hits: 0  Misses: 20  Evictions: 0  Overflows: 0  Memory Usage: 4kB
                           Buffers: shared hit=40
                           ->  Index Scan using locations_pkey on locations d1_0  (cost=0.14..0.19 rows=1 width=73) (actual time=0.000..0.000 rows=1 loops=20)
                                 Index Cond: (id = r1_0.destination_id)
                                 Buffers: shared hit=40
               ->  Memoize  (cost=0.29..0.30 rows=1 width=65) (actual time=0.001..0.001 rows=1 loops=20)
                     Cache Key: te1_0.vehicle_id
                     Cache Mode: logical
                     Hits: 0  Misses: 20  Evictions: 0  Overflows: 0  Memory Usage: 4kB
                     Buffers: shared hit=60
                     ->  Index Scan using vehicles_pkey on vehicles v1_0  (cost=0.28..0.29 rows=1 width=65) (actual time=0.001..0.001 rows=1 loops=20)
                           Index Cond: (id = te1_0.vehicle_id)
                           Buffers: shared hit=60
         ->  Memoize  (cost=0.15..0.18 rows=1 width=132) (actual time=0.001..0.001 rows=1 loops=20)
               Cache Key: v1_0.operator_id
               Cache Mode: logical
               Hits: 2  Misses: 18  Evictions: 0  Overflows: 0  Memory Usage: 5kB
               Buffers: shared hit=36
               ->  Index Scan using bus_operators_pkey on bus_operators o2_0  (cost=0.14..0.17 rows=1 width=132) (actual time=0.001..0.001 rows=1 loops=18)
                     Index Cond: (id = v1_0.operator_id)
                     Buffers: shared hit=36
 Planning:
   Buffers: shared hit=449
 Planning Time: 1.143 ms
 Execution Time: 0.224 ms
```

### Q4b — Tìm chuyến không lọc — count (dạng động Task 2)

```
 Finalize Aggregate  (cost=8666.23..8666.24 rows=1 width=8) (actual time=12.744..13.847 rows=1 loops=1)
   Buffers: shared hit=5751
   ->  Gather  (cost=8666.02..8666.23 rows=2 width=8) (actual time=12.704..13.844 rows=3 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=5751
         ->  Partial Aggregate  (cost=7666.02..7666.03 rows=1 width=8) (actual time=11.877..11.878 rows=1 loops=3)
               Buffers: shared hit=5751
               ->  Hash Join  (cost=19.55..7514.75 rows=60507 width=8) (actual time=0.093..10.117 rows=64659 loops=3)
                     Hash Cond: (te1_0.route_id = r1_0.id)
                     Buffers: shared hit=5751
                     ->  Parallel Seq Scan on trips te1_0  (cost=0.00..7335.25 rows=60507 width=16) (actual time=0.006..5.867 rows=64659 loops=3)
                           Filter: ((departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND ((status)::text = 'SCHEDULED'::text))
                           Rows Removed by Filter: 27408
                           Buffers: shared hit=5609
                     ->  Hash  (cost=12.02..12.02 rows=602 width=8) (actual time=0.058..0.058 rows=602 loops=3)
                           Buckets: 1024  Batches: 1  Memory Usage: 32kB
                           Buffers: shared hit=18
                           ->  Seq Scan on routes r1_0  (cost=0.00..12.02 rows=602 width=8) (actual time=0.003..0.027 rows=602 loops=3)
                                 Buffers: shared hit=18
 Planning:
   Buffers: shared hit=285
 Planning Time: 0.348 ms
 Execution Time: 13.880 ms
```

### Q5 — Lịch sử booking của user — trang

```
 Limit  (cost=0.42..38.27 rows=20 width=103) (actual time=0.012..0.015 rows=20 loops=1)
   Buffers: shared hit=7
   ->  Index Scan using idx_bookings_user_booked on bookings be1_0  (cost=0.42..95.05 rows=50 width=103) (actual time=0.011..0.013 rows=20 loops=1)
         Index Cond: (user_id = 50)
         Buffers: shared hit=7
 Planning:
   Buffers: shared hit=210
 Planning Time: 0.249 ms
 Execution Time: 0.027 ms
```

### Q5c — Lịch sử booking của user — count

```
 Aggregate  (cost=9.43..9.44 rows=1 width=8) (actual time=0.092..0.092 rows=1 loops=1)
   Buffers: shared hit=13
   ->  Index Only Scan using idx_bookings_user_booked on bookings be1_0  (cost=0.42..9.30 rows=50 width=0) (actual time=0.017..0.063 rows=1145 loops=1)
         Index Cond: (user_id = 50)
         Heap Fetches: 0
         Buffers: shared hit=13
 Planning:
   Buffers: shared hit=126
 Planning Time: 0.168 ms
 Execution Time: 0.113 ms
```

### Q6 — countSeats của một chuyến

```
 Aggregate  (cost=8.61..8.62 rows=1 width=8) (actual time=0.023..0.023 rows=1 loops=1)
   Buffers: shared hit=7
   ->  Index Only Scan using idx_bookings_trip_confirmed on bookings be1_0  (cost=0.42..8.58 rows=9 width=4) (actual time=0.018..0.020 rows=28 loops=1)
         Index Cond: (trip_id = 29856)
         Heap Fetches: 0
         Buffers: shared hit=7
 Planning:
   Buffers: shared hit=137
 Planning Time: 0.193 ms
 Execution Time: 0.036 ms
```

### X1 — Vehicle hasAnyTrips (xe không có chuyến)

```
 Result  (cost=0.47..0.48 rows=1 width=1) (actual time=0.026..0.026 rows=1 loops=1)
   Buffers: shared hit=6
   InitPlan 1 (returns $0)
     ->  Index Only Scan using idx_trips_vehicle_id on trips  (cost=0.42..13.64 rows=298 width=0) (actual time=0.024..0.025 rows=0 loops=1)
           Index Cond: (vehicle_id = 455)
           Heap Fetches: 0
           Buffers: shared hit=6
 Planning:
   Buffers: shared hit=114
 Planning Time: 0.158 ms
 Execution Time: 0.041 ms
```

### X2 — Vehicle hasOperationalTrips (xe không có chuyến)

```
 Result  (cost=5.83..5.84 rows=1 width=1) (actual time=0.014..0.014 rows=1 loops=1)
   Buffers: shared hit=6
   InitPlan 1 (returns $0)
     ->  Index Scan using idx_trips_vehicle_id on trips  (cost=0.42..1174.08 rows=217 width=0) (actual time=0.013..0.013 rows=0 loops=1)
           Index Cond: (vehicle_id = 455)
           Filter: ((status)::text = ANY ('{SCHEDULED,IN_PROGRESS}'::text[]))
           Buffers: shared hit=6
 Planning:
   Buffers: shared hit=171
 Planning Time: 0.224 ms
 Execution Time: 0.023 ms
```

### X3 — Operator hasOperationalDependencies (nhà xe không có xe hoạt động)

```
 Result  (cost=33.92..33.93 rows=1 width=1) (actual time=0.059..0.059 rows=1 loops=1)
   Buffers: shared hit=20
   InitPlan 1 (returns $0)
     ->  Seq Scan on vehicles vehicle  (cost=0.00..22.05 rows=1 width=0) (actual time=0.039..0.040 rows=0 loops=1)
           Filter: (((status)::text = ANY ('{ACTIVE,MAINTENANCE}'::text[])) AND (operator_id = 22))
           Rows Removed by Filter: 803
           Buffers: shared hit=10
   InitPlan 2 (returns $2)
     ->  Nested Loop  (cost=7.21..1178.80 rows=251 width=0) (actual time=0.018..0.018 rows=0 loops=1)
           Buffers: shared hit=10
           ->  Seq Scan on vehicles vehicle_1  (cost=0.00..20.04 rows=1 width=8) (actual time=0.018..0.018 rows=0 loops=1)
                 Filter: (operator_id = 22)
                 Rows Removed by Filter: 803
                 Buffers: shared hit=10
           ->  Bitmap Heap Scan on trips trip  (cost=7.21..1156.12 rows=265 width=8) (never executed)
                 Recheck Cond: (vehicle_1.id = vehicle_id)
                 Filter: ((status)::text = ANY ('{SCHEDULED,IN_PROGRESS}'::text[]))
                 ->  Bitmap Index Scan on idx_trips_vehicle_id  (cost=0.00..7.15 rows=363 width=0) (never executed)
                       Index Cond: (vehicle_id = vehicle_1.id)
 Planning:
   Buffers: shared hit=330
 Planning Time: 0.399 ms
 Execution Time: 0.079 ms
```

### X4 — Admin route search lọc destination_id

```
 Sort  (cost=21.15..21.21 rows=22 width=309) (actual time=0.114..0.116 rows=22 loops=1)
   Sort Key: (lower((o1_0.province)::text)), (lower((o1_0.name)::text)), (lower((d1_0.province)::text)), (lower((d1_0.name)::text)), re1_0.id
   Sort Method: quicksort  Memory: 31kB
   Buffers: shared hit=16
   ->  Nested Loop  (cost=13.80..20.66 rows=22 width=309) (actual time=0.053..0.075 rows=22 loops=1)
         Buffers: shared hit=10
         ->  Seq Scan on locations d1_0  (cost=0.00..3.20 rows=1 width=73) (actual time=0.003..0.004 rows=1 loops=1)
               Filter: (id = 7)
               Rows Removed by Filter: 95
               Buffers: shared hit=2
         ->  Hash Join  (cost=13.80..17.02 rows=22 width=108) (actual time=0.030..0.038 rows=22 loops=1)
               Hash Cond: (o1_0.id = re1_0.origin_id)
               Buffers: shared hit=8
               ->  Seq Scan on locations o1_0  (cost=0.00..2.96 rows=96 width=73) (actual time=0.001..0.004 rows=96 loops=1)
                     Buffers: shared hit=2
               ->  Hash  (cost=13.53..13.53 rows=22 width=35) (actual time=0.022..0.022 rows=22 loops=1)
                     Buckets: 1024  Batches: 1  Memory Usage: 10kB
                     Buffers: shared hit=6
                     ->  Seq Scan on routes re1_0  (cost=0.00..13.53 rows=22 width=35) (actual time=0.002..0.016 rows=22 loops=1)
                           Filter: (destination_id = 7)
                           Rows Removed by Filter: 580
                           Buffers: shared hit=6
 Planning:
   Buffers: shared hit=197
 Planning Time: 0.261 ms
 Execution Time: 0.144 ms
```

### X4 khi có `idx_routes_destination_id` (ứng viên bị loại)

```
 Sort  (cost=18.23..18.28 rows=22 width=309) (actual time=0.115..0.117 rows=22 loops=1)
   Sort Key: (lower((o1_0.province)::text)), (lower((o1_0.name)::text)), (lower((d1_0.province)::text)), (lower((d1_0.name)::text)), re1_0.id
   Sort Method: quicksort  Memory: 31kB
   Buffers: shared hit=19
   ->  Nested Loop  (cost=10.87..17.73 rows=22 width=309) (actual time=0.048..0.070 rows=22 loops=1)
         Buffers: shared hit=13
         ->  Seq Scan on locations d1_0  (cost=0.00..3.20 rows=1 width=73) (actual time=0.003..0.005 rows=1 loops=1)
               Filter: (id = 7)
               Rows Removed by Filter: 95
               Buffers: shared hit=2
         ->  Hash Join  (cost=10.87..14.09 rows=22 width=108) (actual time=0.025..0.034 rows=22 loops=1)
               Hash Cond: (o1_0.id = re1_0.origin_id)
               Buffers: shared hit=11
               ->  Seq Scan on locations o1_0  (cost=0.00..2.96 rows=96 width=73) (actual time=0.001..0.004 rows=96 loops=1)
                     Buffers: shared hit=2
               ->  Hash  (cost=10.60..10.60 rows=22 width=35) (actual time=0.019..0.019 rows=22 loops=1)
                     Buckets: 1024  Batches: 1  Memory Usage: 10kB
                     Buffers: shared hit=9
                     ->  Bitmap Heap Scan on routes re1_0  (cost=4.32..10.60 rows=22 width=35) (actual time=0.012..0.016 rows=22 loops=1)
                           Recheck Cond: (destination_id = 7)
                           Heap Blocks: exact=5
                           Buffers: shared hit=9
                           ->  Bitmap Index Scan on idx_routes_destination_id  (cost=0.00..4.32 rows=22 width=0) (actual time=0.010..0.010 rows=22 loops=1)
                                 Index Cond: (destination_id = 7)
                                 Buffers: shared hit=4
 Planning:
   Buffers: shared hit=209
 Planning Time: 0.268 ms
 Execution Time: 0.150 ms
```

## Sau Task 2

Ngày đo: 2026-11-26. Task 2 (nhánh `perf/trip-search-projection`): tìm chuyến dùng `TripSearchRepositoryImpl` (JPQL ghép chuỗi, projection `TripSearchRow`), `countSeats` lọc `CONFIRMED` bằng hằng enum. Cùng database `busbooking-seedtest` (đã có năm index V17, không đổi schema), cùng giá trị đo như Step 1: "bây giờ" `2026-11-26 08:00:00`, tuyến origin 12 → destination 81, ngày `2026-11-30`, destination 7. Trang đầu, `size=20`. Mỗi câu chạy `EXPLAIN (ANALYZE, BUFFERS)` ba lần, ghi lần thứ ba.

### SQL thật từ log Hibernate

Lấy từ `./mvnw -B -ntp test -Dtest=TripSearchRepositoryIntegrationTest,TripRepositoryAdapterTest,TripBookingIntegrationTest,PaginationIntegrationTest,AdminManagementIntegrationTest,CoreCatalogWorkflowIntegrationTest -Dlogging.level.org.hibernate.SQL=debug`.

- `status` của chuyến là **hằng** `te1_0.status='SCHEDULED'` trong mọi câu trang và count.
- Không còn điều kiện dạng `(?=true or ...)`: chỉ điều kiện của tham số có mặt được nối vào.
- Câu count không lọc không còn `join routes`; câu count chỉ join `routes` khi có lọc điểm đi hoặc điểm đến.
- Trang đầu phát ra `offset ? rows fetch first ? rows only` (offset 0). Spring Data bỏ qua câu count khi trang đầu chưa đầy (`PageableExecutionUtils`).

Danh sách cột của câu trang (giống nhau ở mọi dạng):

```sql
select te1_0.id,te1_0.route_id,te1_0.vehicle_id,te1_0.departure_time,te1_0.arrival_time,te1_0.price,
  te1_0.available_seats,te1_0.status,o1_0.name,d1_0.name,r1_0.estimated_duration_minutes,
  v1_0.vehicle_type,v1_0.seat_capacity,o2_0.name
from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id join locations o1_0 on o1_0.id=r1_0.origin_id
  join locations d1_0 on d1_0.id=r1_0.destination_id join vehicles v1_0 on v1_0.id=te1_0.vehicle_id
  join bus_operators o2_0 on o2_0.id=v1_0.operator_id
```

1. Không lọc:
```sql
-- trang
select <cột> from <join như trên>
where te1_0.status='SCHEDULED' and te1_0.departure_time>?
order by te1_0.departure_time,te1_0.id offset ? rows fetch first ? rows only
-- count
select count(te1_0.id) from trips te1_0 where te1_0.status='SCHEDULED' and te1_0.departure_time>?
```
2. Lọc tuyến (điểm đi + điểm đến) + ngày:
```sql
-- trang
select <cột> from <join như trên>
where te1_0.status='SCHEDULED' and te1_0.departure_time>? and r1_0.origin_id=? and r1_0.destination_id=?
  and te1_0.departure_time>=? and te1_0.departure_time<?
order by te1_0.departure_time,te1_0.id offset ? rows fetch first ? rows only
-- count (dạng này từ log của destination + ngày; origin + destination + ngày nối thêm r1_0.origin_id=? cùng chỗ)
select count(te1_0.id) from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id
where te1_0.status='SCHEDULED' and te1_0.departure_time>? and r1_0.destination_id=?
  and te1_0.departure_time>=? and te1_0.departure_time<?
```
3. Chỉ lọc điểm đến:
```sql
-- trang
select <cột> from <join như trên>
where te1_0.status='SCHEDULED' and te1_0.departure_time>? and r1_0.destination_id=?
order by te1_0.departure_time,te1_0.id offset ? rows fetch first ? rows only
-- count (dạng chỉ lọc điểm đi trong log: ... and r1_0.origin_id=?)
select count(te1_0.id) from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id
where te1_0.status='SCHEDULED' and te1_0.departure_time>? and r1_0.destination_id=?
```
4. `countSeats` — `status` giờ là **hằng** `'CONFIRMED'`, không còn tham số:
```sql
select coalesce(sum(be1_0.quantity),0) from bookings be1_0 where be1_0.trip_id=? and be1_0.status='CONFIRMED'
```

### Tóm tắt

| Truy vấn | Sau V17, SQL cũ (ms) | Sau Task 2 (ms) | Quét `trips` / `bookings` |
|---|---:|---:|---|
| T1 — Không lọc — trang | 0.204 (Q3a) | 0.177 | Index Scan using idx_trips_departure_id |
| T1c — Không lọc — count | ~14–15 (Q4a/Q4b, Parallel Seq Scan) | 6.829 | Parallel Index Only Scan using idx_trips_departure_id |
| T2 — Tuyến + ngày — trang | 0.145 (Q1a) | 0.127 | Index Scan using idx_trips_route_departure |
| T2c — Tuyến + ngày — count | 0.072 (Q2a) | 0.072 | Index Scan using idx_trips_route_departure |
| T3 — Chỉ điểm đến — trang | — (không đo ở Task 1) | 0.508 | Index Scan using idx_trips_departure_id |
| T3c — Chỉ điểm đến — count | — (không đo ở Task 1) | 10.263 | **Parallel Seq Scan on trips** |
| Q6 — `countSeats` với hằng `'CONFIRMED'` | 0.04 (custom plan) | 0.042 | Index Only Scan using idx_bookings_trip_confirmed |

Kết quả: cả ba dạng câu **trang** và câu count không lọc / lọc tuyến + ngày dùng index bộ phận của `trips`. Câu count không lọc nhanh gấp đôi vì không còn join `routes` (Index Only Scan thay cho Seq Scan). `countSeats` dùng `idx_bookings_trip_confirmed` mà không còn phụ thuộc custom plan.

**Còn lại một `Seq Scan on trips`:** T3c (count chỉ lọc điểm đến, destination 7 có 22 tuyến, 6.337 chuyến khớp). Planner ước Hash Join + Parallel Seq Scan rẻ hơn (cost 8515) so với Nested Loop qua `idx_trips_route_departure` (cost 14977), dù Nested Loop thực tế chạy 3,6 ms so với 10,3 ms. Nguyên nhân là chi phí: `random_page_cost=4` (mặc định đĩa quay) trong khi dữ liệu nằm hết trong cache. Thử trong **session** (không đổi cấu hình hay schema):

- `SET enable_seqscan=off; SET enable_hashjoin=off; SET enable_mergejoin=off; SET enable_bitmapscan=off` → Nested Loop, Index Scan using idx_trips_route_departure (loops=22), 3.601 ms.
- `SET random_page_cost=1.1` → planner tự chọn Nested Loop + Index Scan using idx_trips_route_departure, 3.754 ms.

Không có hình dạng JPQL nào trong phạm vi Task 2 đổi được lựa chọn này; đòn bẩy là `random_page_cost` của server (ngoài phạm vi, chưa áp dụng).

### T1 — Không lọc — trang

```sql
select te1_0.id,te1_0.route_id,te1_0.vehicle_id,te1_0.departure_time,te1_0.arrival_time,te1_0.price,te1_0.available_seats,te1_0.status,o1_0.name,d1_0.name,r1_0.estimated_duration_minutes,v1_0.vehicle_type,v1_0.seat_capacity,o2_0.name from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id join locations o1_0 on o1_0.id=r1_0.origin_id join locations d1_0 on d1_0.id=r1_0.destination_id join vehicles v1_0 on v1_0.id=te1_0.vehicle_id join bus_operators o2_0 on o2_0.id=v1_0.operator_id where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00' order by te1_0.departure_time,te1_0.id offset 0 rows fetch first 20 rows only
```
```
                                                                                    QUERY PLAN                                                                                     
-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------
 Limit  (cost=1.45..7.64 rows=20 width=158) (actual time=0.032..0.114 rows=20 loops=1)
   Buffers: shared hit=247
   ->  Nested Loop  (cost=1.45..45008.87 rows=145217 width=158) (actual time=0.031..0.113 rows=20 loops=1)
         Buffers: shared hit=247
         ->  Nested Loop  (cost=1.30..41420.87 rows=145217 width=140) (actual time=0.028..0.098 rows=20 loops=1)
               Buffers: shared hit=211
               ->  Nested Loop  (cost=1.01..37570.27 rows=145217 width=107) (actual time=0.025..0.076 rows=20 loops=1)
                     Buffers: shared hit=151
                     ->  Nested Loop  (cost=0.86..33944.95 rows=145217 width=93) (actual time=0.022..0.063 rows=20 loops=1)
                           Buffers: shared hit=111
                           ->  Nested Loop  (cost=0.71..30319.63 rows=145217 width=79) (actual time=0.019..0.049 rows=20 loops=1)
                                 Buffers: shared hit=81
                                 ->  Index Scan using idx_trips_departure_id on trips te1_0  (cost=0.42..26520.98 rows=145217 width=59) (actual time=0.013..0.026 rows=20 loops=1)
                                       Index Cond: (departure_time > '2026-11-26 08:00:00'::timestamp without time zone)
                                       Buffers: shared hit=21
                                 ->  Memoize  (cost=0.29..0.30 rows=1 width=28) (actual time=0.001..0.001 rows=1 loops=20)
                                       Cache Key: te1_0.route_id
                                       Cache Mode: logical
                                       Hits: 0  Misses: 20  Evictions: 0  Overflows: 0  Memory Usage: 3kB
                                       Buffers: shared hit=60
                                       ->  Index Scan using routes_pkey on routes r1_0  (cost=0.28..0.29 rows=1 width=28) (actual time=0.001..0.001 rows=1 loops=20)
                                             Index Cond: (id = te1_0.route_id)
                                             Buffers: shared hit=60
                           ->  Memoize  (cost=0.15..0.20 rows=1 width=30) (actual time=0.001..0.001 rows=1 loops=20)
                                 Cache Key: r1_0.origin_id
                                 Cache Mode: logical
                                 Hits: 5  Misses: 15  Evictions: 0  Overflows: 0  Memory Usage: 3kB
                                 Buffers: shared hit=30
                                 ->  Index Scan using locations_pkey on locations o1_0  (cost=0.14..0.19 rows=1 width=30) (actual time=0.000..0.000 rows=1 loops=15)
                                       Index Cond: (id = r1_0.origin_id)
                                       Buffers: shared hit=30
                     ->  Memoize  (cost=0.15..0.20 rows=1 width=30) (actual time=0.001..0.001 rows=1 loops=20)
                           Cache Key: r1_0.destination_id
                           Cache Mode: logical
                           Hits: 0  Misses: 20  Evictions: 0  Overflows: 0  Memory Usage: 3kB
                           Buffers: shared hit=40
                           ->  Index Scan using locations_pkey on locations d1_0  (cost=0.14..0.19 rows=1 width=30) (actual time=0.000..0.000 rows=1 loops=20)
                                 Index Cond: (id = r1_0.destination_id)
                                 Buffers: shared hit=40
               ->  Memoize  (cost=0.29..0.30 rows=1 width=41) (actual time=0.001..0.001 rows=1 loops=20)
                     Cache Key: te1_0.vehicle_id
                     Cache Mode: logical
                     Hits: 0  Misses: 20  Evictions: 0  Overflows: 0  Memory Usage: 3kB
                     Buffers: shared hit=60
                     ->  Index Scan using vehicles_pkey on vehicles v1_0  (cost=0.28..0.29 rows=1 width=41) (actual time=0.001..0.001 rows=1 loops=20)
                           Index Cond: (id = te1_0.vehicle_id)
                           Buffers: shared hit=60
         ->  Memoize  (cost=0.15..0.18 rows=1 width=34) (actual time=0.001..0.001 rows=1 loops=20)
               Cache Key: v1_0.operator_id
               Cache Mode: logical
               Hits: 2  Misses: 18  Evictions: 0  Overflows: 0  Memory Usage: 3kB
               Buffers: shared hit=36
               ->  Index Scan using bus_operators_pkey on bus_operators o2_0  (cost=0.14..0.17 rows=1 width=34) (actual time=0.000..0.000 rows=1 loops=18)
                     Index Cond: (id = v1_0.operator_id)
                     Buffers: shared hit=36
 Planning:
   Buffers: shared hit=413
 Planning Time: 1.146 ms
 Execution Time: 0.177 ms
(59 rows)
```

### T1c — Không lọc — count

```sql
select count(te1_0.id) from trips te1_0 where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00'
```
```
                                                                                  QUERY PLAN                                                                                   
-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------
 Finalize Aggregate  (cost=5101.71..5101.72 rows=1 width=8) (actual time=6.012..6.802 rows=1 loops=1)
   Buffers: shared hit=749
   ->  Gather  (cost=5101.49..5101.70 rows=2 width=8) (actual time=5.980..6.800 rows=3 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=749
         ->  Partial Aggregate  (cost=4101.49..4101.50 rows=1 width=8) (actual time=5.197..5.197 rows=1 loops=3)
               Buffers: shared hit=749
               ->  Parallel Index Only Scan using idx_trips_departure_id on trips te1_0  (cost=0.42..3950.22 rows=60507 width=8) (actual time=0.012..3.497 rows=64659 loops=3)
                     Index Cond: (departure_time > '2026-11-26 08:00:00'::timestamp without time zone)
                     Heap Fetches: 0
                     Buffers: shared hit=749
 Planning:
   Buffers: shared hit=136
 Planning Time: 0.178 ms
 Execution Time: 6.829 ms
(16 rows)
```

### T2 — Tuyến + ngày — trang

```sql
select te1_0.id,te1_0.route_id,te1_0.vehicle_id,te1_0.departure_time,te1_0.arrival_time,te1_0.price,te1_0.available_seats,te1_0.status,o1_0.name,d1_0.name,r1_0.estimated_duration_minutes,v1_0.vehicle_type,v1_0.seat_capacity,o2_0.name from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id join locations o1_0 on o1_0.id=r1_0.origin_id join locations d1_0 on d1_0.id=r1_0.destination_id join vehicles v1_0 on v1_0.id=te1_0.vehicle_id join bus_operators o2_0 on o2_0.id=v1_0.operator_id where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00' and r1_0.origin_id=12 and r1_0.destination_id=81 and te1_0.departure_time>='2026-11-30 00:00:00' and te1_0.departure_time<'2026-12-01 00:00:00' order by te1_0.departure_time,te1_0.id offset 0 rows fetch first 20 rows only
```
```
                                                                                                                                            QUERY PLAN                                                                                                                                             
---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------
 Limit  (cost=32.76..32.77 rows=3 width=158) (actual time=0.091..0.092 rows=12 loops=1)
   Buffers: shared hit=89
   ->  Sort  (cost=32.76..32.77 rows=3 width=158) (actual time=0.090..0.091 rows=12 loops=1)
         Sort Key: te1_0.departure_time, te1_0.id
         Sort Method: quicksort  Memory: 28kB
         Buffers: shared hit=89
         ->  Nested Loop  (cost=1.11..32.73 rows=3 width=158) (actual time=0.038..0.075 rows=12 loops=1)
               Buffers: shared hit=83
               ->  Nested Loop  (cost=0.97..32.22 rows=3 width=140) (actual time=0.035..0.068 rows=12 loops=1)
                     Buffers: shared hit=59
                     ->  Nested Loop  (cost=0.70..31.23 rows=3 width=107) (actual time=0.027..0.053 rows=12 loops=1)
                           Buffers: shared hit=23
                           ->  Nested Loop  (cost=0.28..14.71 rows=1 width=56) (actual time=0.018..0.021 rows=1 loops=1)
                                 Buffers: shared hit=10
                                 ->  Nested Loop  (cost=0.28..11.50 rows=1 width=42) (actual time=0.015..0.017 rows=1 loops=1)
                                       Buffers: shared hit=8
                                       ->  Index Scan using uk_routes_origin_destination on routes r1_0  (cost=0.28..8.29 rows=1 width=28) (actual time=0.008..0.008 rows=1 loops=1)
                                             Index Cond: ((origin_id = 12) AND (destination_id = 81))
                                             Buffers: shared hit=6
                                       ->  Seq Scan on locations o1_0  (cost=0.00..3.20 rows=1 width=30) (actual time=0.007..0.008 rows=1 loops=1)
                                             Filter: (id = 12)
                                             Rows Removed by Filter: 95
                                             Buffers: shared hit=2
                                 ->  Seq Scan on locations d1_0  (cost=0.00..3.20 rows=1 width=30) (actual time=0.003..0.003 rows=1 loops=1)
                                       Filter: (id = 81)
                                       Rows Removed by Filter: 95
                                       Buffers: shared hit=2
                           ->  Index Scan using idx_trips_route_departure on trips te1_0  (cost=0.42..16.49 rows=3 width=59) (actual time=0.007..0.030 rows=12 loops=1)
                                 Index Cond: ((route_id = r1_0.id) AND (departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND (departure_time >= '2026-11-30 00:00:00'::timestamp without time zone) AND (departure_time < '2026-12-01 00:00:00'::timestamp without time zone))
                                 Buffers: shared hit=13
                     ->  Index Scan using vehicles_pkey on vehicles v1_0  (cost=0.28..0.33 rows=1 width=41) (actual time=0.001..0.001 rows=1 loops=12)
                           Index Cond: (id = te1_0.vehicle_id)
                           Buffers: shared hit=36
               ->  Index Scan using bus_operators_pkey on bus_operators o2_0  (cost=0.14..0.17 rows=1 width=34) (actual time=0.000..0.000 rows=1 loops=12)
                     Index Cond: (id = v1_0.operator_id)
                     Buffers: shared hit=24
 Planning:
   Buffers: shared hit=410
 Planning Time: 0.633 ms
 Execution Time: 0.127 ms
(40 rows)
```

### T2c — Tuyến + ngày — count

```sql
select count(te1_0.id) from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00' and r1_0.origin_id=12 and r1_0.destination_id=81 and te1_0.departure_time>='2026-11-30 00:00:00' and te1_0.departure_time<'2026-12-01 00:00:00'
```
```
                                                                                                                                   QUERY PLAN                                                                                                                                    
---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------
 Aggregate  (cost=24.82..24.83 rows=1 width=8) (actual time=0.045..0.046 rows=1 loops=1)
   Buffers: shared hit=19
   ->  Nested Loop  (cost=0.70..24.81 rows=3 width=8) (actual time=0.019..0.043 rows=12 loops=1)
         Buffers: shared hit=19
         ->  Index Scan using uk_routes_origin_destination on routes r1_0  (cost=0.28..8.29 rows=1 width=8) (actual time=0.009..0.009 rows=1 loops=1)
               Index Cond: ((origin_id = 12) AND (destination_id = 81))
               Buffers: shared hit=6
         ->  Index Scan using idx_trips_route_departure on trips te1_0  (cost=0.42..16.49 rows=3 width=16) (actual time=0.009..0.032 rows=12 loops=1)
               Index Cond: ((route_id = r1_0.id) AND (departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND (departure_time >= '2026-11-30 00:00:00'::timestamp without time zone) AND (departure_time < '2026-12-01 00:00:00'::timestamp without time zone))
               Buffers: shared hit=13
 Planning:
   Buffers: shared hit=299
 Planning Time: 0.319 ms
 Execution Time: 0.072 ms
(14 rows)
```

### T3 — Chỉ điểm đến — trang

```sql
select te1_0.id,te1_0.route_id,te1_0.vehicle_id,te1_0.departure_time,te1_0.arrival_time,te1_0.price,te1_0.available_seats,te1_0.status,o1_0.name,d1_0.name,r1_0.estimated_duration_minutes,v1_0.vehicle_type,v1_0.seat_capacity,o2_0.name from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id join locations o1_0 on o1_0.id=r1_0.origin_id join locations d1_0 on d1_0.id=r1_0.destination_id join vehicles v1_0 on v1_0.id=te1_0.vehicle_id join bus_operators o2_0 on o2_0.id=v1_0.operator_id where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00' and r1_0.destination_id=7 order by te1_0.departure_time,te1_0.id offset 0 rows fetch first 20 rows only
```
```
                                                                                     QUERY PLAN                                                                                     
------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------
 Limit  (cost=1.29..118.24 rows=20 width=158) (actual time=0.034..0.443 rows=20 loops=1)
   Buffers: shared hit=1646
   ->  Nested Loop  (cost=1.29..31034.60 rows=5307 width=158) (actual time=0.034..0.441 rows=20 loops=1)
         Buffers: shared hit=1646
         ->  Nested Loop  (cost=1.14..30896.70 rows=5307 width=140) (actual time=0.030..0.426 rows=20 loops=1)
               Buffers: shared hit=1614
               ->  Nested Loop  (cost=0.86..30541.28 rows=5307 width=107) (actual time=0.025..0.399 rows=20 loops=1)
                     Buffers: shared hit=1554
                     ->  Nested Loop  (cost=0.86..30471.74 rows=5307 width=93) (actual time=0.022..0.390 rows=20 loops=1)
                           Buffers: shared hit=1552
                           ->  Nested Loop  (cost=0.71..30321.40 rows=5307 width=79) (actual time=0.019..0.379 rows=20 loops=1)
                                 Buffers: shared hit=1530
                                 ->  Index Scan using idx_trips_departure_id on trips te1_0  (cost=0.42..26520.98 rows=145217 width=59) (actual time=0.012..0.122 rows=608 loops=1)
                                       Index Cond: (departure_time > '2026-11-26 08:00:00'::timestamp without time zone)
                                       Buffers: shared hit=453
                                 ->  Memoize  (cost=0.29..0.31 rows=1 width=28) (actual time=0.000..0.000 rows=0 loops=608)
                                       Cache Key: te1_0.route_id
                                       Cache Mode: logical
                                       Hits: 249  Misses: 359  Evictions: 0  Overflows: 0  Memory Usage: 26kB
                                       Buffers: shared hit=1077
                                       ->  Index Scan using routes_pkey on routes r1_0  (cost=0.28..0.30 rows=1 width=28) (actual time=0.000..0.000 rows=0 loops=359)
                                             Index Cond: (id = te1_0.route_id)
                                             Filter: (destination_id = 7)
                                             Rows Removed by Filter: 1
                                             Buffers: shared hit=1077
                           ->  Memoize  (cost=0.15..0.90 rows=1 width=30) (actual time=0.000..0.000 rows=1 loops=20)
                                 Cache Key: r1_0.origin_id
                                 Cache Mode: logical
                                 Hits: 9  Misses: 11  Evictions: 0  Overflows: 0  Memory Usage: 2kB
                                 Buffers: shared hit=22
                                 ->  Index Scan using locations_pkey on locations o1_0  (cost=0.14..0.89 rows=1 width=30) (actual time=0.000..0.000 rows=1 loops=11)
                                       Index Cond: (id = r1_0.origin_id)
                                       Buffers: shared hit=22
                     ->  Materialize  (cost=0.00..3.21 rows=1 width=30) (actual time=0.000..0.000 rows=1 loops=20)
                           Buffers: shared hit=2
                           ->  Seq Scan on locations d1_0  (cost=0.00..3.20 rows=1 width=30) (actual time=0.002..0.004 rows=1 loops=1)
                                 Filter: (id = 7)
                                 Rows Removed by Filter: 95
                                 Buffers: shared hit=2
               ->  Memoize  (cost=0.29..0.30 rows=1 width=41) (actual time=0.001..0.001 rows=1 loops=20)
                     Cache Key: te1_0.vehicle_id
                     Cache Mode: logical
                     Hits: 0  Misses: 20  Evictions: 0  Overflows: 0  Memory Usage: 3kB
                     Buffers: shared hit=60
                     ->  Index Scan using vehicles_pkey on vehicles v1_0  (cost=0.28..0.29 rows=1 width=41) (actual time=0.001..0.001 rows=1 loops=20)
                           Index Cond: (id = te1_0.vehicle_id)
                           Buffers: shared hit=60
         ->  Memoize  (cost=0.15..0.18 rows=1 width=34) (actual time=0.001..0.001 rows=1 loops=20)
               Cache Key: v1_0.operator_id
               Cache Mode: logical
               Hits: 4  Misses: 16  Evictions: 0  Overflows: 0  Memory Usage: 3kB
               Buffers: shared hit=32
               ->  Index Scan using bus_operators_pkey on bus_operators o2_0  (cost=0.14..0.17 rows=1 width=34) (actual time=0.001..0.001 rows=1 loops=16)
                     Index Cond: (id = v1_0.operator_id)
                     Buffers: shared hit=32
 Planning:
   Buffers: shared hit=417
 Planning Time: 0.979 ms
 Execution Time: 0.508 ms
(59 rows)
```

### T3c — Chỉ điểm đến — count

```sql
select count(te1_0.id) from trips te1_0 join routes r1_0 on r1_0.id=te1_0.route_id where te1_0.status='SCHEDULED' and te1_0.departure_time>'2026-11-26 08:00:00' and r1_0.destination_id=7
```
```
                                                                     QUERY PLAN                                                                     
----------------------------------------------------------------------------------------------------------------------------------------------------
 Finalize Aggregate  (cost=8514.75..8514.76 rows=1 width=8) (actual time=9.165..10.236 rows=1 loops=1)
   Buffers: shared hit=5751
   ->  Gather  (cost=8514.53..8514.74 rows=2 width=8) (actual time=9.130..10.234 rows=3 loops=1)
         Workers Planned: 2
         Workers Launched: 2
         Buffers: shared hit=5751
         ->  Partial Aggregate  (cost=7514.53..7514.54 rows=1 width=8) (actual time=8.310..8.311 rows=1 loops=3)
               Buffers: shared hit=5751
               ->  Hash Join  (cost=13.80..7509.00 rows=2211 width=8) (actual time=0.058..8.250 rows=2112 loops=3)
                     Hash Cond: (te1_0.route_id = r1_0.id)
                     Buffers: shared hit=5751
                     ->  Parallel Seq Scan on trips te1_0  (cost=0.00..7335.25 rows=60507 width=16) (actual time=0.006..6.172 rows=64659 loops=3)
                           Filter: ((departure_time > '2026-11-26 08:00:00'::timestamp without time zone) AND ((status)::text = 'SCHEDULED'::text))
                           Rows Removed by Filter: 27408
                           Buffers: shared hit=5609
                     ->  Hash  (cost=13.53..13.53 rows=22 width=8) (actual time=0.022..0.022 rows=22 loops=3)
                           Buckets: 1024  Batches: 1  Memory Usage: 9kB
                           Buffers: shared hit=18
                           ->  Seq Scan on routes r1_0  (cost=0.00..13.53 rows=22 width=8) (actual time=0.003..0.018 rows=22 loops=3)
                                 Filter: (destination_id = 7)
                                 Rows Removed by Filter: 580
                                 Buffers: shared hit=18
 Planning:
   Buffers: shared hit=296
 Planning Time: 0.341 ms
 Execution Time: 10.263 ms
(26 rows)
```

### Q6 — `countSeats` với hằng `'CONFIRMED'`

```sql
select coalesce(sum(be1_0.quantity),0) from bookings be1_0 where be1_0.trip_id=29856 and be1_0.status='CONFIRMED'
```
```
                                                                       QUERY PLAN                                                                       
--------------------------------------------------------------------------------------------------------------------------------------------------------
 Aggregate  (cost=8.61..8.62 rows=1 width=8) (actual time=0.029..0.029 rows=1 loops=1)
   Buffers: shared hit=7
   ->  Index Only Scan using idx_bookings_trip_confirmed on bookings be1_0  (cost=0.42..8.58 rows=9 width=4) (actual time=0.023..0.025 rows=28 loops=1)
         Index Cond: (trip_id = 29856)
         Heap Fetches: 0
         Buffers: shared hit=7
 Planning:
   Buffers: shared hit=137
 Planning Time: 0.189 ms
 Execution Time: 0.042 ms
(10 rows)
```
