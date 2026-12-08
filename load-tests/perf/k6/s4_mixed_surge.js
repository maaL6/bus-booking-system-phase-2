// S4 - a search surge next to a steady stream of bookings. Open model.
// Bookings arrive at one fixed rate for the whole run; searches arrive at a rate that grows step by
// step, past what the read path can serve. The question is what the surge does to the bookings.
//
// Each step runs two scenarios with their own VUs, so searches that hang cannot use up the VUs that
// send bookings: "step_<search rate>" (searches, the S1 mix) and "book_<search rate>" (bookings, as S2).
import http from 'k6/http';
import { Counter } from 'k6/metrics';
import { searchUrl, tripUrl, bookingRequest, REQUEST_TIMEOUT } from './lib/target.js';
import { pickRoute, pickDate, pickBookableTrip, pick, loginUsers } from './lib/data.js';
import { record, summaryThresholds, writeSummary, TREND_STATS } from './lib/measure.js';

const created = new Counter('booking_created');
const conflict = new Counter('booking_conflict');
const errors = new Counter('booking_error');

const WARMUP = __ENV.WARMUP === '1';
const STEP_SECONDS = parseInt(__ENV.STEP_SECONDS || '60', 10);
const WARMUP_SECONDS = parseInt(__ENV.WARMUP_SECONDS || '90', 10);
const BOOKING_RATE = parseInt(__ENV.BOOKING_RATE || '300', 10);
const SEARCH_RATES = (__ENV.RATES || '400,800,1600,2400,3200,4000').split(',').map((r) => parseInt(r, 10));

function arrival(exec, rate, index, maxVUs) {
    return {
        executor: 'constant-arrival-rate', exec, rate, timeUnit: '1s',
        duration: `${WARMUP ? WARMUP_SECONDS : STEP_SECONDS}s`, startTime: `${index * STEP_SECONDS}s`,
        preAllocatedVUs: Math.min(maxVUs, Math.max(50, rate)), maxVUs, gracefulStop: '0s',
    };
}

const scenarios = {};
if (WARMUP) {
    scenarios.warmup = arrival('search', SEARCH_RATES[0], 0, 4000);
    scenarios.warmup_book = arrival('book', Math.min(BOOKING_RATE, 100), 0, 2000);
} else {
    SEARCH_RATES.forEach((rate, index) => {
        scenarios[`step_${rate}`] = arrival('search', rate, index, 6000);
        scenarios[`book_${rate}`] = arrival('book', BOOKING_RATE, index, 3000);
    });
}

export const options = {
    scenarios,
    setupTimeout: '10m',
    thresholds: summaryThresholds(scenarios, ['search', 'booking'], {
        booking_created: ['count>=0'], booking_conflict: ['count>=0'], booking_error: ['count>=0'],
    }),
    summaryTrendStats: TREND_STATS,
};

export function setup() {
    return { tokens: loginUsers(parseInt(__ENV.USERS || '200', 10)) };
}

export function search() {
    const draw = Math.random();
    let name;
    let url;
    if (draw < 0.7) {
        name = 'search_route_date';
        url = searchUrl({ ...pickRoute(), departureDate: pickDate() });
    } else if (draw < 0.8) {
        name = 'search_route';
        url = searchUrl(pickRoute());
    } else {
        name = 'trip_detail';
        url = tripUrl(pickBookableTrip());
    }
    const response = http.get(url, { timeout: REQUEST_TIMEOUT, tags: { kind: 'search', name } });
    record(response, 'search', response.status === 200);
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
