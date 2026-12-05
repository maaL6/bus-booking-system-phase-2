// S2 - booking to saturation. Open model. Many accounts, many trips, 1 or 2 seats per booking.
// No Idempotency-Key, so both code bases receive the same request.
// 201 = booked, 409 = no seats left (a correct answer, not a failure), anything else = failure.
import http from 'k6/http';
import { Counter } from 'k6/metrics';
import { bookingRequest } from './lib/target.js';
import { pickBookableTrip, pick, loginUsers } from './lib/data.js';
import { arrivalSteps, record, summaryThresholds, writeSummary, TREND_STATS } from './lib/measure.js';

const created = new Counter('booking_created');
const conflict = new Counter('booking_conflict');
const errors = new Counter('booking_error');

const scenarios = arrivalSteps([100, 200, 400, 800, 1200, 1600, 2400], 'book', 3000);

export const options = {
    scenarios,
    setupTimeout: '10m',
    thresholds: summaryThresholds(scenarios, ['booking'], {
        booking_created: ['count>=0'], booking_conflict: ['count>=0'], booking_error: ['count>=0'],
    }),
    summaryTrendStats: TREND_STATS,
};

export function setup() {
    return { tokens: loginUsers(parseInt(__ENV.USERS || '200', 10)) };
}

export function book(data) {
    const request = bookingRequest(pick(data.tokens), pickBookableTrip(), Math.random() < 0.5 ? 1 : 2);
    const response = http.post(request.url, request.body, { ...request.params, tags: { kind: 'booking', name: 'booking' } });
    const booked = response.status === 201 || response.status === 200;
    const soldOut = response.status === 409;
    if (booked) { created.add(1); } else if (soldOut) { conflict.add(1); } else { errors.add(1); }
    record(response, 'booking', booked || soldOut);
}

export function handleSummary(data) {
    return writeSummary(data);
}
