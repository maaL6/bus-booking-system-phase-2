// S3 - seat contention: 500 users go for the same 5 trips (about 40 seats each), 3 attempts per user.
// Correct outcome: exactly `contentionSeats` bookings succeed, the rest get 409, the seat counters add up.
// A 503/429 with a retry hint is retried after 1 s (up to 5 times), as a real client would.
import http from 'k6/http';
import { sleep } from 'k6';
import exec from 'k6/execution';
import { Counter } from 'k6/metrics';
import { bookingRequest } from './lib/target.js';
import { meta, loginUsers } from './lib/data.js';
import { record, summaryThresholds, writeSummary, TREND_STATS } from './lib/measure.js';

const created = new Counter('booking_created');
const conflict = new Counter('booking_conflict');
const busy = new Counter('booking_busy');
const errors = new Counter('booking_error');

const scenarios = {
    contention: { executor: 'per-vu-iterations', vus: 500, iterations: 3, maxDuration: '5m' },
};

export const options = {
    scenarios,
    setupTimeout: '10m',
    thresholds: summaryThresholds(scenarios, ['booking'], {
        booking_created: [`count==${meta.contentionSeats}`],
        booking_error: ['count==0'],
        booking_conflict: ['count>=0'],
        booking_busy: ['count>=0'],
    }),
    summaryTrendStats: TREND_STATS,
};

export function setup() {
    return { tokens: loginUsers(parseInt(__ENV.USERS || '200', 10)) };
}

export default function (data) {
    const vu = exec.vu.idInTest;
    const token = data.tokens[vu % data.tokens.length];
    const tripId = meta.contentionTripIds[(vu + exec.vu.iterationInScenario) % meta.contentionTripIds.length];
    const request = bookingRequest(token, tripId, 1);
    for (let attempt = 0; attempt < 6; attempt++) {
        const response = http.post(request.url, request.body, { ...request.params, tags: { kind: 'booking', name: 'booking' } });
        const booked = response.status === 201 || response.status === 200;
        const soldOut = response.status === 409;
        const retryable = response.status === 503 || response.status === 429;
        if (retryable && attempt < 5) {
            busy.add(1);
            sleep(1);
            continue;
        }
        if (booked) { created.add(1); } else if (soldOut) { conflict.add(1); } else { errors.add(1); }
        record(response, 'booking', booked || soldOut);
        return;
    }
}

export function handleSummary(data) {
    return writeSummary(data);
}
