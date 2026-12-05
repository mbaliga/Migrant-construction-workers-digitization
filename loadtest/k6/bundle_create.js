// POST /v1/bundles with pre-signed bodies (unique UUIDv7 ids per body, ECDSA P-256 signatures made by the fixture generator);
// 15% of calls replay an already-sent body and must answer 200 (idempotent), new ones 201.
//   k6 run -e BASE_URL=http://localhost:8080 -e VUS=32 -e DURATION=60s loadtest/k6/bundle_create.js
import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';
import { BASE, techs, options as base } from './common.js';

export const options = base();

const sent = [];
export default function () {
  // VU i walks tech (i mod n)'s bodies in order; iteration number is per-VU so bodies never repeat across VUs when VUS <= techs.length
  const t = techs[(exec.vu.idInTest - 1) % techs.length];
  const idx = Math.floor((exec.vu.idInTest - 1) / techs.length) * 1000000 + exec.vu.iterationInInstance;
  const headers = { Authorization: `Bearer ${t.token}`, 'Content-Type': 'application/json' };
  let body, expect;
  if (sent.length > 0 && Math.random() < 0.15) {
    body = sent[Math.floor(Math.random() * sent.length)]; expect = 200;
  } else if (exec.vu.iterationInInstance < t.bundles.length) {
    body = t.bundles[exec.vu.iterationInInstance]; expect = 201; sent.push(body);
  } else {
    body = sent[0] || t.bundles[0]; expect = 200;
  }
  const r = http.post(`${BASE}/v1/bundles`, body, { headers, tags: { name: expect === 201 ? 'POST /v1/bundles (create)' : 'POST /v1/bundles (replay)' } });
  check(r, { [`status ${expect}`]: (x) => x.status === expect });
}
