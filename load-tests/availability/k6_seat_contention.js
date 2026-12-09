import http from 'k6/http';
import { sleep } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const TOKENS = JSON.parse(__ENV.TOKENS_JSON || '[]');
const TRIP_IDS = JSON.parse(__ENV.TRIP_IDS_JSON || '[]');
const VUS = Number(__ENV.VUS || '200');
const ITERATIONS_PER_VU = Number(__ENV.ITERS || '3');

const booked201 = new Counter('book_201');
const soldOut409 = new Counter('book_409');
const busy503 = new Counter('book_503');
const rate429 = new Counter('book_429');
const failedAfterRetries = new Counter('book_failed_after_retries');

export const options = {
  scenarios: {
    contention: {
      executor: 'per-vu-iterations',
      vus: VUS,
      iterations: ITERATIONS_PER_VU,
      maxDuration: '120s',
    },
  },
  summaryTrendStats: ['min', 'avg', 'med', 'p(95)', 'p(99)', 'max'],
};

export default function () {
  const token = TOKENS[(__VU - 1) % TOKENS.length];
  const tripId = TRIP_IDS[(__VU + __ITER) % TRIP_IDS.length];
  const key = `s3-vu${__VU}-it${__ITER}-${Date.now()}`;
  const payload = JSON.stringify({
    tripId: tripId,
    passengerName: 'Kaggle Contention',
    passengerPhone: '0901234567',
    quantity: 1,
  });
  const params = {
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${token}`,
      'Idempotency-Key': key,
    },
    timeout: '10s',
  };

  for (let attempt = 0; attempt <= 5; attempt++) {
    const res = http.post(`${BASE_URL}/api/bookings`, payload, params);
    if (res.status === 201) {
      booked201.add(1);
      return;
    }
    if (res.status === 409) {
      soldOut409.add(1);
      return;
    }
    if (res.status === 503) {
      busy503.add(1);
      if (attempt < 5) {
        sleep(0.5);
        continue;
      }
      failedAfterRetries.add(1);
      return;
    }
    if (res.status === 429) {
      rate429.add(1);
      if (attempt < 5) {
        sleep(0.5);
        continue;
      }
      failedAfterRetries.add(1);
      return;
    }
    failedAfterRetries.add(1);
    return;
  }
}
