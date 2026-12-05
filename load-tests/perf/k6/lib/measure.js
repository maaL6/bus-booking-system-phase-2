// Metrics and scenario plumbing shared by every script.
//
// Each load step is its own scenario ("step_<rate>"), so k6's built-in `scenario` tag splits the numbers
// by step. Latency is recorded only for accepted responses: a fast error must not make p95 look better.
import { Counter, Trend } from 'k6/metrics';

export const latencyOk = new Trend('lat_ok', true);
export const responseBytes = new Trend('resp_bytes');
export const requests = new Counter('req_total');
export const failures = new Counter('req_failed');

// Why requests were not accepted: one counter per HTTP status (0 = no response: timeout or reset).
const STATUSES = [0, 400, 401, 403, 404, 409, 429, 500, 502, 503, 504];
const byStatus = {};
STATUSES.forEach((status) => { byStatus[status] = new Counter(`rejected_status_${status}`); });
const otherStatus = new Counter('rejected_status_other');

const WARMUP = __ENV.WARMUP === '1';
const STEP_SECONDS = parseInt(__ENV.STEP_SECONDS || '60', 10);
const WARMUP_SECONDS = parseInt(__ENV.WARMUP_SECONDS || '90', 10);

// Records one response. `accepted` says whether the status is a correct answer for this request.
export function record(response, kind, accepted) {
    const tags = { kind };
    requests.add(1, tags);
    if (accepted) {
        latencyOk.add(response.timings.duration, tags);
        responseBytes.add(response.body ? response.body.length : 0, tags);
    } else {
        failures.add(1, tags);
        (byStatus[response.status] || otherStatus).add(1);
    }
}

function parseRates(defaults) {
    const raw = __ENV.RATES;
    return raw ? raw.split(',').map((r) => parseInt(r, 10)) : defaults;
}

// Open-model steps: a fixed arrival rate per step, one scenario per step, run back to back.
export function arrivalSteps(defaultRates, exec, maxVUs) {
    const rates = parseRates(defaultRates);
    const scenarios = {};
    if (WARMUP) {
        scenarios.warmup = {
            executor: 'constant-arrival-rate', exec, rate: rates[0], timeUnit: '1s',
            duration: `${WARMUP_SECONDS}s`, preAllocatedVUs: 50, maxVUs,
        };
        return scenarios;
    }
    rates.forEach((rate, index) => {
        scenarios[`step_${rate}`] = {
            executor: 'constant-arrival-rate', exec, rate, timeUnit: '1s',
            duration: `${STEP_SECONDS}s`, startTime: `${index * STEP_SECONDS}s`,
            preAllocatedVUs: Math.min(maxVUs, Math.max(50, rate)), maxVUs,
            gracefulStop: '0s',
        };
    });
    return scenarios;
}

// Sub-metrics appear in the summary only when a threshold names them: declare an always-true one for
// every (scenario, kind) pair so handleSummary gets the per-step numbers.
export function summaryThresholds(scenarios, kinds, extra) {
    const thresholds = Object.assign({}, extra || {});
    Object.keys(scenarios).forEach((scenario) => {
        thresholds[`dropped_iterations{scenario:${scenario}}`] = ['count>=0'];
        thresholds[`iterations{scenario:${scenario}}`] = ['count>=0'];
        // All kinds together, for the capacity verdict of the step.
        thresholds[`lat_ok{scenario:${scenario}}`] = ['max>=0'];
        thresholds[`req_total{scenario:${scenario}}`] = ['count>=0'];
        thresholds[`req_failed{scenario:${scenario}}`] = ['count>=0'];
        kinds.forEach((kind) => {
            const selector = `{scenario:${scenario},kind:${kind}}`;
            thresholds[`lat_ok${selector}`] = ['max>=0'];
            thresholds[`resp_bytes${selector}`] = ['max>=0'];
            thresholds[`req_total${selector}`] = ['count>=0'];
            thresholds[`req_failed${selector}`] = ['count>=0'];
        });
    });
    return thresholds;
}

export const TREND_STATS = ['count', 'avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'];

export function writeSummary(data) {
    const out = {};
    if (!WARMUP && __ENV.OUT_DIR) {
        out[`${__ENV.OUT_DIR}/summary.json`] = JSON.stringify(data);
    }
    const lines = [];
    Object.keys(data.metrics).filter((name) => name.startsWith('req_total{')).sort().forEach((name) => {
        const selector = name.slice('req_total'.length);
        const total = data.metrics[name].values.count;
        const failed = (data.metrics[`req_failed${selector}`] || { values: { count: 0 } }).values.count;
        const lat = (data.metrics[`lat_ok${selector}`] || { values: {} }).values;
        lines.push(`${selector} total=${total} failed=${failed} p50=${fmt(lat.med)} p95=${fmt(lat['p(95)'])} p99=${fmt(lat['p(99)'])}`);
    });
    out.stdout = lines.join('\n') + '\n';
    return out;
}

function fmt(value) {
    return value === undefined || value === 0 ? '-' : `${value.toFixed(1)}ms`;
}
