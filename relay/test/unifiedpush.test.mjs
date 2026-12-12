import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { spawn } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { UnifiedPushClient, validateUnifiedPushEndpoint, isUnifiedPushEndpoint, isAllowedHost } from '../src/unifiedpush.mjs';

test('validateUnifiedPushEndpoint accepts HTTPS public URLs and blocks unsafe schemes, loopback, IPv6-mapped, and metadata hosts', () => {
  assert.equal(validateUnifiedPushEndpoint('https://ntfy.sh/upAbCdEf123456'), 'https://ntfy.sh/upAbCdEf123456');
  assert.equal(validateUnifiedPushEndpoint('http://ntfy.sh/upAbCdEf123456'), null);
  assert.equal(validateUnifiedPushEndpoint('https://169.254.169.254/latest/meta-data'), null);
  assert.equal(validateUnifiedPushEndpoint('https://metadata.google.internal/computeMetadata/v1/'), null);
  assert.equal(validateUnifiedPushEndpoint('https://user:pass@ntfy.sh/topic'), null);
  assert.equal(validateUnifiedPushEndpoint('https://192.168.1.50/topic'), null);
  assert.equal(validateUnifiedPushEndpoint('https://192.168.1.50/topic', { allowPrivate: true }), 'https://192.168.1.50/topic');

  // HTTPS loopback must be rejected unless allowLoopback is explicitly enabled.
  assert.equal(validateUnifiedPushEndpoint('https://127.0.0.1/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://localhost/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[::1]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://127.0.0.1/up', { allowLoopback: true }), 'https://127.0.0.1/up');
  assert.equal(validateUnifiedPushEndpoint('http://127.0.0.1:8080/up', { allowLoopback: true }), 'http://127.0.0.1:8080/up');

  // IPv6-mapped IPv4 (normalized to hex by WHATWG URL) and special IPv6 ranges must be blocked.
  assert.equal(validateUnifiedPushEndpoint('https://[::ffff:169.254.169.254]/latest/meta-data'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[::ffff:169.254.169.254]/latest/meta-data', { allowPrivate: true, allowLoopback: true }), null);
  assert.equal(validateUnifiedPushEndpoint('https://[::ffff:127.0.0.1]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[::ffff:10.0.0.1]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[::]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[fe90::1]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[fc00::1]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[100::1]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[64:ff9b::169.254.169.254]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[ff02::1]/up'), null);
  assert.equal(isAllowedHost('2001:4860:4860::8888'), true);
  assert.equal(isAllowedHost('fe90::1'), false);

  assert.equal(isUnifiedPushEndpoint('https://ntfy.sh/abc'), true);
  assert.equal(isUnifiedPushEndpoint('abc123:APA91bToken'), false);
});

test('UnifiedPushClient sends nested JSON payload envelope without double-escaping and sets TTL, Urgency, and Topic headers', async () => {
  const calls = [];
  const client = new UnifiedPushClient({
    fetchImpl: async (url, init) => {
      calls.push({ url, init });
      return new Response('ok', { status: 200 });
    },
  });

  const future = Math.floor(Date.now() / 1000) + 120;
  const result = await client.send('https://ntfy.sh/upTestTopic123', {
    payload: { conduit: { type: 'response.ready' }, conduit_e2e: { v: 1 } },
    pushType: 'alert',
    collapseId: 'chat:abc-123',
    priority: 10,
    expiration: future,
  });

  assert.equal(result.ok, true);
  assert.equal(result.status, 200);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, 'https://ntfy.sh/upTestTopic123');
  assert.equal(calls[0].init.method, 'POST');
  assert.equal(calls[0].init.redirect, 'manual');
  assert.equal(calls[0].init.headers.urgency, 'high');
  assert.equal(calls[0].init.headers.topic, 'chatabc-123');
  assert.ok(Number(calls[0].init.headers.ttl) > 0);
  const parsedBody = JSON.parse(calls[0].init.body);
  assert.equal(parsedBody.push_type, 'alert');
  assert.equal(parsedBody.collapse_id, 'chat:abc-123');
  assert.deepEqual(parsedBody.payload, { conduit: { type: 'response.ready' }, conduit_e2e: { v: 1 } });

  // A 3.6KB JSON payload with nested quotes must NOT falsely overflow 4096 bytes.
  const largeValid = { conduit: { type: 'response.ready' }, text: '"'.repeat(1700) };
  assert.ok(Buffer.byteLength(JSON.stringify(largeValid)) < 3800);
  const largeRes = await client.send('https://ntfy.sh/upTestTopic123', { payload: largeValid });
  assert.equal(largeRes.ok, true);
});

test('UnifiedPushClient pinned lookup refuses DNS resolution to metadata, loopback, or private IPs', async () => {
  const blockedTargets = [
    [{ address: '169.254.169.254', family: 4 }],
    [{ address: '127.0.0.1', family: 4 }],
    [{ address: '10.0.0.5', family: 4 }],
    [{ address: '::ffff:169.254.169.254', family: 6 }],
    [{ address: 'fe80::1', family: 6 }],
    [{ address: '93.184.216.34', family: 4 }, { address: '169.254.169.254', family: 4 }],
  ];
  for (const resolved of blockedTargets) {
    const client = new UnifiedPushClient({
      lookupImpl: async () => resolved,
    });
    const result = await client.send('https://rebind.example.com/up', { payload: { a: 1 } });
    assert.deepEqual(result, { ok: false, status: 400, reason: 'BadDeviceToken' });
  }
});

test('UnifiedPushClient maps 404/410 to Unregistered and 413 to PayloadTooLarge', async () => {
  const gone = new UnifiedPushClient({
    fetchImpl: async () => new Response('gone', { status: 410 }),
  });
  assert.deepEqual(await gone.send('https://ntfy.sh/upGone', { payload: { a: 1 } }), {
    ok: false,
    status: 410,
    reason: 'Unregistered',
  });

  const huge = new UnifiedPushClient({
    fetchImpl: async () => new Response('ok', { status: 200 }),
  });
  assert.deepEqual(await huge.send('https://ntfy.sh/upHuge', { payload: { blob: 'x'.repeat(5000) } }), {
    ok: false,
    status: 413,
    reason: 'PayloadTooLarge',
  });
});

test('UnifiedPushClient sendPinned handles mid-body TCP reset without uncaught res error', async () => {
  const resettingServer = createServer((req, res) => {
    req.resume();
    res.writeHead(200, { 'content-length': '1000' });
    res.write('partial');
    setTimeout(() => res.socket?.destroy(), 10);
  });
  await new Promise((resolve) => resettingServer.listen(0, '127.0.0.1', resolve));
  const port = resettingServer.address().port;
  try {
    const client = new UnifiedPushClient({ allowLoopback: true });
    const result = await client.send(`http://127.0.0.1:${port}/rst`, { payload: { a: 1 } });
    assert.equal(result.ok, true);
    assert.equal(result.status, 200);
    // Allow delayed socket.destroy() to fire and verify no uncaught exception escapes.
    await new Promise((resolve) => setTimeout(resolve, 40));
  } finally {
    resettingServer.close();
  }
});

test('UnifiedPush-only relay enforces token proof on POST/PUT installations and rejects raw APNs hex tokens', async () => {
  const received = [];
  const distributor = createServer((req, res) => {
    let raw = '';
    req.setEncoding('utf8');
    req.on('data', (c) => { raw += c; });
    req.on('end', () => {
      received.push({ url: req.url, body: JSON.parse(raw) });
      res.writeHead(200).end('ok');
    });
  });
  await new Promise((resolve) => distributor.listen(0, '127.0.0.1', resolve));
  const distPort = distributor.address().port;
  const endpoint1 = `http://127.0.0.1:${distPort}/up1`;
  const endpoint2 = `http://127.0.0.1:${distPort}/up2`;

  const dir = mkdtempSync(join(tmpdir(), 'conduit-up-relay-'));
  const port = 19000 + Math.floor(Math.random() * 10000);
  const child = spawn(process.execPath, ['src/server.mjs'], {
    cwd: new URL('..', import.meta.url),
    env: {
      ...process.env,
      HOST: '127.0.0.1',
      PORT: String(port),
      PUBLIC_URL: `https://relay.example.test`,
      DATA_PATH: join(dir, 'relay.json'),
      APNS_TOPIC: 'app.conduit.android',
      UNIFIEDPUSH_ENABLED: '1',
      RELAY_TOKEN_PROOF: 'required',
      RELAY_TEST_SEAMS: '1',
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  try {
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('relay did not start')), 5000);
      child.stdout.on('data', (chunk) => {
        if (String(chunk).includes('Conduit push relay listening')) {
          clearTimeout(timer);
          resolve();
        }
      });
      child.once('exit', (code) => {
        clearTimeout(timer);
        reject(new Error(`relay exited early (${code})`));
      });
    });

    const base = `http://127.0.0.1:${port}`;
    const post = (path, body, auth) => fetch(`${base}${path}`, {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        ...(auth ? { authorization: `Bearer ${auth}` } : {}),
      },
      body: JSON.stringify(body),
    });
    const put = (path, body, auth) => fetch(`${base}${path}`, {
      method: 'PUT',
      headers: {
        'content-type': 'application/json',
        authorization: `Bearer ${auth}`,
      },
      body: JSON.stringify(body),
    });

    // 1. UnifiedPush-only relay must reject raw 64-char hex APNs token.
    const hexRes = await post('/v1/installations', {
      bundle_id: 'app.conduit.android',
      device_token: 'a'.repeat(64),
      environment: 'production',
    });
    assert.equal(hexRes.status, 400);

    // 2. UnifiedPush registration without token_proof must fail with 403 token_proof_required.
    const noProof = await post('/v1/installations', {
      bundle_id: 'app.conduit.android',
      platform: 'unifiedpush',
      endpoint: endpoint1,
      environment: 'production',
    });
    assert.equal(noProof.status, 403);
    assert.equal((await noProof.json()).error, 'token_proof_required');

    // 3. Request token challenge for endpoint1 -> pushed to distributor.
    const challengeRes = await post('/v1/token-challenges', {
      bundle_id: 'app.conduit.android',
      platform: 'unifiedpush',
      endpoint: endpoint1,
      environment: 'production',
    });
    assert.equal(challengeRes.status, 202);
    assert.equal(received.length, 1);
    const nonce1 = received[0].body.payload.conduit_token_challenge;
    assert.ok(typeof nonce1 === 'string' && nonce1.length === 43);

    // 4. Register endpoint1 with proof -> 201 Created.
    const createdRes = await post('/v1/installations', {
      bundle_id: 'app.conduit.android',
      platform: 'unifiedpush',
      endpoint: endpoint1,
      environment: 'production',
      token_proof: nonce1,
    });
    assert.equal(createdRes.status, 201);
    const created = await createdRes.json();

    // 5. Updating to endpoint2 without proof -> 403 token_proof_required.
    const moveNoProof = await put(`/v1/installations/${created.installation.id}`, {
      platform: 'unifiedpush',
      endpoint: endpoint2,
    }, created.credential);
    assert.equal(moveNoProof.status, 403);

    // 6. Challenge endpoint2 and move with proof -> 200 OK.
    const ch2 = await post('/v1/token-challenges', {
      bundle_id: 'app.conduit.android',
      platform: 'unifiedpush',
      endpoint: endpoint2,
      environment: 'production',
    });
    assert.equal(ch2.status, 202);
    const nonce2 = received[1].body.payload.conduit_token_challenge;
    const moved = await put(`/v1/installations/${created.installation.id}`, {
      platform: 'unifiedpush',
      endpoint: endpoint2,
      token_proof: nonce2,
    }, created.credential);
    assert.equal(moved.status, 200);
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    distributor.close();
    rmSync(dir, { recursive: true, force: true });
  }
});
