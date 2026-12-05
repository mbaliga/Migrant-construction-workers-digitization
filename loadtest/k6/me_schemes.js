// GET /v1/me/schemes as a worker: the app's home screen, 20% of calls revalidate with If-None-Match.
//   k6 run -e BASE_URL=http://localhost:8080 -e VUS=32 -e DURATION=60s loadtest/k6/me_schemes.js
import http from 'k6/http';
import { check } from 'k6';
import { BASE, workers, options as base } from './common.js';

export const options = base();

const etags = {};
export default function () {
  const w = workers[Math.floor(Math.random() * workers.length)];
  const headers = { Authorization: `Bearer ${w.token}`, 'Accept-Language': ['te', 'hi', 'en'][Math.floor(Math.random() * 3)] };
  if (etags[w.worker_id] && Math.random() < 0.3) headers['If-None-Match'] = etags[w.worker_id];
  const r = http.get(`${BASE}/v1/me/schemes`, { headers, tags: { name: 'GET /v1/me/schemes' } });
  if (r.headers['Etag']) etags[w.worker_id] = r.headers['Etag'];
  check(r, { 'status 200/304': (x) => x.status === 200 || x.status === 304 });
}
