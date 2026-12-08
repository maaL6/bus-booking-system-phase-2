// S0 - low load, the Phase 1 shape: 20 users, 0.2-0.6 s think time, 60 s. Nothing is saturated, so the
// numbers show the cost of one request, i.e. what the extra gateway hop adds.
import http from 'k6/http';
import { sleep } from 'k6';
import { searchUrl, tripUrl, REQUEST_TIMEOUT } from './lib/target.js';
import { pickRoute, pickDate, pickBookableTrip } from './lib/data.js';
import { record, summaryThresholds, writeSummary, TREND_STATS } from './lib/measure.js';

const WARMUP = __ENV.WARMUP === '1';
const scenarios = {
    [WARMUP ? 'warmup' : 'closed_20vu']: {
        executor: 'constant-vus', vus: 20,
        duration: WARMUP ? `${__ENV.WARMUP_SECONDS || 90}s` : `${__ENV.STEP_SECONDS || 60}s`,
    },
};
const KINDS = ['search_route_date', 'trip_detail'];

export const options = {
    scenarios,
    thresholds: summaryThresholds(scenarios, KINDS),
    summaryTrendStats: TREND_STATS,
};

export default function () {
    const params = { timeout: REQUEST_TIMEOUT };
    if (Math.random() < 0.75) {
        const route = pickRoute();
        const response = http.get(searchUrl({ ...route, departureDate: pickDate() }),
            { ...params, tags: { kind: 'search_route_date', name: 'search_route_date' } });
        record(response, 'search_route_date', response.status === 200);
    } else {
        const response = http.get(tripUrl(pickBookableTrip()), { ...params, tags: { kind: 'trip_detail', name: 'trip_detail' } });
        record(response, 'trip_detail', response.status === 200);
    }
    sleep(0.2 + Math.random() * 0.4);
}

export function handleSummary(data) {
    return writeSummary(data);
}
