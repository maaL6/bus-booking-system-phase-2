// S1 - trip search to saturation. Open model: the arrival rate is fixed per step, so a slow system
// cannot hide behind think time. 70 % search by route and date, 10 % by route only (init returns every
// trip of the route, the current code one page of 20), 20 % trip detail.
import http from 'k6/http';
import { searchUrl, tripUrl, REQUEST_TIMEOUT } from './lib/target.js';
import { pickRoute, pickDate, pickBookableTrip } from './lib/data.js';
import { arrivalSteps, record, summaryThresholds, writeSummary, TREND_STATS } from './lib/measure.js';

const scenarios = arrivalSteps([50, 100, 200, 400, 800, 1600, 2400, 3200], 'search', 4000);
const KINDS = ['search_route_date', 'search_route', 'trip_detail'];

export const options = {
    scenarios,
    thresholds: summaryThresholds(scenarios, KINDS),
    summaryTrendStats: TREND_STATS,
};

export function search() {
    const params = { timeout: REQUEST_TIMEOUT };
    const draw = Math.random();
    let kind;
    let url;
    if (draw < 0.7) {
        kind = 'search_route_date';
        url = searchUrl({ ...pickRoute(), departureDate: pickDate() });
    } else if (draw < 0.8) {
        kind = 'search_route';
        url = searchUrl(pickRoute());
    } else {
        kind = 'trip_detail';
        url = tripUrl(pickBookableTrip());
    }
    const response = http.get(url, { ...params, tags: { kind, name: kind } });
    record(response, kind, response.status === 200);
}

export function handleSummary(data) {
    return writeSummary(data);
}
