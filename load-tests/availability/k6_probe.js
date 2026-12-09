import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const TRIP_ID = __ENV.TRIP_ID || '1';
const DURATION = __ENV.DURATION || '30s';
const RATE = Number(__ENV.RATE || '10');

const status2xx = new Counter('http_2xx');
const status4xx = new Counter('http_4xx');
const status5xx = new Counter('http_5xx');
const connErr = new Counter('http_conn_err');
const okLatency = new Trend('ok_latency_ms', true);

export const options = {
  scenarios: {
    steady_read: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: Math.max(10, RATE * 2),
      maxVUs: Math.max(30, RATE * 5),
    },
  },
  summaryTrendStats: ['min', 'avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

const PATHS = ['/api/trips?page=0&size=20', '/api/locations', `/api/trips/${TRIP_ID}`];

export default function () {
  const path = PATHS[(__ITER) % PATHS.length];
  const res = http.get(`${BASE_URL}${path}`, { timeout: '5s' });
  if (res.status === 0) {
    connErr.add(1);
  } else if (res.status >= 200 && res.status < 300) {
    status2xx.add(1);
    okLatency.add(res.timings.duration);
  } else if (res.status >= 400 && res.status < 500) {
    status4xx.add(1);
  } else if (res.status >= 500) {
    status5xx.add(1);
  }
}
