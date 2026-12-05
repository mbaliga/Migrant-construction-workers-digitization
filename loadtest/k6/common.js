// Shared helpers for the k6 scenarios. Fixtures come from `./gradlew :api:loadFixtures` (see loadtest/README.md).
import { SharedArray } from 'k6/data';

export const BASE = __ENV.BASE_URL || 'http://localhost:8080';
export const VUS = parseInt(__ENV.VUS || '32');
export const DURATION = __ENV.DURATION || '60s';

export const workers = new SharedArray('workers', () => JSON.parse(open('../data/workers.json')));
export const techs = new SharedArray('techs', () => JSON.parse(open('../data/techs.json')));

// Closed model, constant VUs, thresholds are the working targets from docs/architecture.md (99.5% of worker requests < 1 s).
export function options(extraThresholds) {
  return {
    scenarios: { steady: { executor: 'constant-vus', vus: VUS, duration: DURATION, gracefulStop: '5s' } },
    thresholds: Object.assign({ http_req_failed: ['rate<0.01'], http_req_duration: ['p(95)<500', 'p(99)<1000'] }, extraThresholds || {}),
    summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  };
}
