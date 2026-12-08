// S1b - GET /api/trips with no filter, five times, one user. One illustrative data point for
// pagination: init returns the whole table, the current code one page. No warm-up, no repetitions.
import http from 'k6/http';
import { BASE_URL } from './lib/target.js';
import { record, summaryThresholds, writeSummary, TREND_STATS } from './lib/measure.js';

const scenarios = {
    unbounded: { executor: 'per-vu-iterations', vus: 1, iterations: 5, maxDuration: '11m' },
};

export const options = {
    scenarios,
    thresholds: summaryThresholds(scenarios, ['list_all']),
    summaryTrendStats: TREND_STATS,
};

export default function () {
    const response = http.get(`${BASE_URL}/api/trips`, { timeout: '120s', tags: { kind: 'list_all', name: 'list_all' } });
    console.log(`list_all status=${response.status} ms=${response.timings.duration.toFixed(0)} bytes=${response.body ? response.body.length : 0}`);
    record(response, 'list_all', response.status === 200);
}

export function handleSummary(data) {
    return writeSummary(data);
}
