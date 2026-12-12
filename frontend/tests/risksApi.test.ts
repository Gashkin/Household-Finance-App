import { test } from 'node:test';
import assert from 'node:assert/strict';
import { disableRiskEmails, loadRisks, RiskError, updateRisks } from '../src/api/risks.ts';

test('risk transport bypasses the cache and sends exact settings and revisions only on explicit writes', async t => {
  const { signal } = new AbortController();
  const requests: { path: string; options: RequestInit }[] = [];
  t.mock.method(globalThis, 'fetch', async (path: string, options: RequestInit) => {
    requests.push({ path, options });
    return Response.json({ revision: requests.length });
  });
  const initial = await loadRisks(signal);
  const saved = await updateRisks(initial.revision, { path: 'settings', horizonDays: 7, bufferEuro: '10.01' });
  await updateRisks(saved.revision, { path: 'decision', id: 'item', action: 'SNOOZE', until: '2026-12-23' });

  assert.equal(requests[0].options.signal, signal);
  assert.deepEqual(requests.map(({ path, options }) => [
    path, options.method ?? 'GET', options.cache, options.body && JSON.parse(String(options.body)),
  ]), [
    ['/api/risks', 'GET', 'no-store', undefined],
    ['/api/risks/settings', 'PUT', 'no-store', { revision: 1, horizonDays: 7, bufferEuro: '10.01' }],
    ['/api/risks/decision', 'POST', 'no-store', { revision: 2, id: 'item', action: 'SNOOZE', until: '2026-12-23' }],
  ]);
});

test('failed decisions expose the status without replaying the write or surfacing private server text', async t => {
  let attempts = 0;
  t.mock.method(globalThis, 'fetch', async () => {
    attempts++;
    return new Response('Synthetic private server detail', { status: 409 });
  });
  await assert.rejects(updateRisks(2, { path: 'decision', id: 'item', action: 'ACKNOWLEDGE' }), error =>
    error instanceof RiskError && error.status === 409 && !error.message.includes('private'));
  assert.equal(attempts, 1);
});

test('standalone risk email opt-out needs no destination, revision, or inbox reload', async t => {
  let status = 204;
  const calls = t.mock.method(globalThis, 'fetch', async (url: string, options: RequestInit) => {
    assert.equal(url, '/api/risks/email');
    assert.equal(options.method, 'DELETE');
    assert.equal(options.body, undefined);
    return new Response(null, { status });
  });
  await disableRiskEmails();
  assert.equal(calls.mock.callCount(), 1);
  status = 403;
  await assert.rejects(disableRiskEmails(), error => error instanceof RiskError && error.status === 403);
  assert.equal(calls.mock.callCount(), 2);
});
