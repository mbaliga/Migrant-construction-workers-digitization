// GET /v1/sync as a field tech: snapshot pages (limit 200) until has_more=false, then incremental polls; 3% of polls restart a snapshot (new device).
//   k6 run -e BASE_URL=http://localhost:8080 -e VUS=32 -e DURATION=60s loadtest/k6/sync_pull.js
import http from 'k6/http';
import { check } from 'k6';
import { BASE, techs, options as base } from './common.js';

export const options = base();

let t = null, cursor = null, more = false;   // per-VU state (each VU has its own JS runtime)
export default function () {
  if (t === null) t = techs[Math.floor(Math.random() * techs.length)];
  if (cursor !== null && !more && Math.random() < 0.03) cursor = null;
  const kind = cursor === null || more ? 'snapshot page' : 'incremental poll';
  const url = `${BASE}/v1/sync?limit=200` + (cursor ? `&since=${encodeURIComponent(cursor)}` : '');
  const r = http.get(url, { headers: { Authorization: `Bearer ${t.token}` }, tags: { name: `GET /v1/sync (${kind})` } });
  if (check(r, { 'status 200': (x) => x.status === 200 })) {
    const j = r.json();
    cursor = j.next_cursor; more = j.has_more;
  }
}
