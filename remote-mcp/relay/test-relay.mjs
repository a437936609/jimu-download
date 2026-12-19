import http from 'http';
import assert from 'assert/strict';
import { WebSocket } from 'ws';
import { createRelayServer } from './server.mjs';

function httpRequest({ port, method = 'GET', path = '/', headers = {}, body = null }) {
  return new Promise((resolve, reject) => {
    const reqHeaders = { ...headers };
    let payloadBuf = null;
    if (body !== null && body !== undefined) {
      if (Buffer.isBuffer(body)) {
        payloadBuf = body;
      } else if (typeof body === 'string') {
        payloadBuf = Buffer.from(body, 'utf8');
      } else {
        payloadBuf = Buffer.from(JSON.stringify(body), 'utf8');
        if (!reqHeaders['Content-Type'] && !reqHeaders['content-type']) {
          reqHeaders['Content-Type'] = 'application/json';
        }
      }
      reqHeaders['Content-Length'] = String(payloadBuf.length);
    }

    const req = http.request(
      {
        hostname: '127.0.0.1',
        port,
        method,
        path,
        headers: reqHeaders,
      },
      (res) => {
        const chunks = [];
        res.on('data', (chunk) => chunks.push(chunk));
        res.on('end', () => {
          const buf = Buffer.concat(chunks);
          const contentType = res.headers['content-type'] || '';
          let json = null;
          if (contentType.includes('application/json')) {
            try {
              json = JSON.parse(buf.toString('utf8'));
            } catch {
              json = null;
            }
          }
          resolve({
            status: res.statusCode,
            headers: res.headers,
            body: buf,
            text: buf.toString('utf8'),
            json,
          });
        });
      }
    );

    req.on('error', reject);
    if (payloadBuf) req.write(payloadBuf);
    req.end();
  });
}

function connectDevice(port, { headers = {}, path = '/ws/device' } = {}) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`ws://127.0.0.1:${port}${path}`, { headers });
    const inbox = [];
    const waiters = [];

    ws.on('message', (data) => {
      const msg = JSON.parse(data.toString('utf8'));
      const idx = waiters.findIndex((w) => w.predicate(msg));
      if (idx !== -1) {
        const [waiter] = waiters.splice(idx, 1);
        clearTimeout(waiter.timer);
        waiter.resolve(msg);
      } else {
        inbox.push(msg);
      }
    });

    const helper = {
      ws,
      inbox,
      send(obj) {
        ws.send(JSON.stringify(obj));
      },
      nextMessage(predicate = () => true, timeoutMs = 3000) {
        const idx = inbox.findIndex(predicate);
        if (idx !== -1) {
          const [msg] = inbox.splice(idx, 1);
          return Promise.resolve(msg);
        }
        return new Promise((res, rej) => {
          const timer = setTimeout(() => {
            const wIdx = waiters.indexOf(entry);
            if (wIdx !== -1) waiters.splice(wIdx, 1);
            rej(new Error(`Timed out waiting for WS message (${timeoutMs}ms)`));
          }, timeoutMs);
          const entry = { predicate, resolve: res, reject: rej, timer };
          waiters.push(entry);
        });
      },
      waitClose(timeoutMs = 3000) {
        if (ws.readyState === WebSocket.CLOSED) return Promise.resolve({ code: 1005, reason: '' });
        return new Promise((res, rej) => {
          const timer = setTimeout(() => rej(new Error('Timed out waiting for WS close')), timeoutMs);
          ws.once('close', (code, reasonBuf) => {
            clearTimeout(timer);
            res({ code, reason: reasonBuf ? reasonBuf.toString('utf8') : '' });
          });
        });
      },
      close() {
        return new Promise((res) => {
          if (ws.readyState === WebSocket.CLOSED) {
            res();
            return;
          }
          ws.once('close', () => res());
          ws.close();
        });
      },
    };

    ws.once('open', () => resolve(helper));
    ws.once('unexpected-response', (_req, res) => {
      const err = new Error(`Unexpected WS response: ${res.statusCode}`);
      err.statusCode = res.statusCode;
      res.resume();
      reject(err);
    });
    ws.once('error', (err) => {
      if (ws.readyState !== WebSocket.OPEN) reject(err);
    });
  });
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

const tests = [];
function test(name, fn) {
  tests.push({ name, fn });
}

// ============================================================================
// 1. /health baseline & route hygiene
// ============================================================================
test('GET /health returns clean status without leaking sensitive fields', async () => {
  const relay = createRelayServer({
    host: '127.0.0.1',
    port: 0,
    quiet: true,
    maxSessions: 100,
    maxSessionsPerIp: 5,
    maxWsPerIp: 5,
  });
  const { port } = await relay.listen();
  try {
    const res = await httpRequest({ port, method: 'GET', path: '/health' });
    assert.equal(res.status, 200);
    assert.equal(res.json.ok, true);
    assert.equal(res.json.waiting, 0);
    assert.equal(res.json.paired, 0);
    assert.equal(res.json.sessions, 0);
    assert.equal(res.json.maxSessions, 100);
    assert.equal(typeof res.json.uptimeSec, 'number');
    assert.ok(res.json.uptimeSec >= 0);
    assert.deepEqual(
      Object.keys(res.json).sort(),
      ['maxSessions', 'ok', 'paired', 'sessions', 'transports', 'uptimeSec', 'waiting']
    );
    assert.equal(res.headers['cache-control'], 'no-store');

    const badMethod = await httpRequest({ port, method: 'POST', path: '/health' });
    assert.equal(badMethod.status, 405);

    const notFound = await httpRequest({ port, method: 'GET', path: '/no-such-route' });
    assert.equal(notFound.status, 404);
  } finally {
    await relay.close();
  }
});

// ============================================================================
// 2. Optional RELAY_ACCESS_SECRET enforcement
// ============================================================================
test('capacity limits reject excess WS upgrades and register_pair with capacity_full / ip_capacity_full', async () => {
  // Case A: 全局会话满 → 下一握手直接 503（空闲 WS 也计入 maxSessions）
  {
    const relay = createRelayServer({
      host: '127.0.0.1',
      port: 0,
      quiet: true,
      maxSessions: 1,
      maxSessionsPerIp: 5,
      maxWsPerIp: 5,
    });
    const { port } = await relay.listen();
    const d1 = await connectDevice(port);
    try {
      d1.send({ type: 'register_pair', pairCode: 'CAP001', ttlSec: 120 });
      const waiting = await d1.nextMessage((m) => m.type === 'waiting_pair');
      assert.ok(waiting.sessionId);

      const health = await httpRequest({ port, method: 'GET', path: '/health' });
      assert.equal(health.json.sessions, 1);
      assert.equal(health.json.maxSessions, 1);

      let rejected = false;
      try {
        await connectDevice(port);
      } catch (err) {
        rejected = true;
        assert.equal(err.statusCode, 503);
      }
      assert.equal(rejected, true);
    } finally {
      await d1.close();
      await relay.close();
    }
  }

  // Case B: 全局仍有空位，但单 IP 会话满 → register 返回 ip_capacity_full
  {
    const relay = createRelayServer({
      host: '127.0.0.1',
      port: 0,
      quiet: true,
      maxSessions: 10,
      maxSessionsPerIp: 1,
      maxWsPerIp: 5,
    });
    const { port } = await relay.listen();
    const d1 = await connectDevice(port);
    const d2 = await connectDevice(port);
    try {
      d1.send({ type: 'register_pair', pairCode: 'IPCAP01', ttlSec: 120 });
      await d1.nextMessage((m) => m.type === 'waiting_pair');

      d2.send({ type: 'register_pair', pairCode: 'IPCAP02', ttlSec: 120 });
      const err = await d2.nextMessage((m) => m.type === 'error');
      assert.equal(err.error, 'ip_capacity_full');
    } finally {
      await d1.close();
      await d2.close();
      await relay.close();
    }
  }
});

test('RELAY_ACCESS_SECRET protects WS /ws/device and POST /api/pair/claim with timingSafeEqual', async () => {
  const secret = 'lynkco-top-secret-998877';
  const relay = createRelayServer({
    host: '127.0.0.1',
    port: 0,
    accessSecret: secret,
    quiet: true,
    maxSessions: 0,
    maxSessionsPerIp: 0,
    maxWsPerIp: 0,
  });
  const { port } = await relay.listen();
  try {
    // /health stays accessible without secret
    const health = await httpRequest({ port, path: '/health' });
    assert.equal(health.status, 200);

    // Invalid WS path -> 404
    await assert.rejects(
      () => connectDevice(port, { path: '/ws/other', headers: { 'X-Relay-Secret': secret } }),
      (err) => err.statusCode === 404
    );

    // Missing secret on WS -> 401
    await assert.rejects(
      () => connectDevice(port),
      (err) => err.statusCode === 401
    );

    // Wrong secret on WS -> 401
    await assert.rejects(
      () => connectDevice(port, { headers: { 'X-Relay-Secret': 'wrong-secret' } }),
      (err) => err.statusCode === 401
    );

    // Valid secret on WS -> succeeds
    const dev = await connectDevice(port, { headers: { 'X-Relay-Secret': secret } });
    dev.send({ type: 'register_pair', pairCode: 'SEC9-8877', ttlSec: 600, deviceMeta: { model: 'Lynk05' } });
    const waiting = await dev.nextMessage((m) => m.type === 'waiting_pair');
    assert.match(waiting.sessionId, /^s_[0-9a-f]{16}$/);

    // Missing secret on pair/claim -> 401
    const claimNoSecret = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      body: { pairCode: 'SEC9-8877', clientName: 'TestMCP' },
    });
    assert.equal(claimNoSecret.status, 401);

    // Wrong secret on pair/claim -> 401
    const claimBadSecret = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      headers: { 'X-Relay-Secret': 'wrong-secret-length-mismatch' },
      body: { pairCode: 'SEC9-8877', clientName: 'TestMCP' },
    });
    assert.equal(claimBadSecret.status, 401);

    // Correct secret on pair/claim -> 200
    const claimOk = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      headers: { 'X-Relay-Secret': secret },
      body: { pairCode: 'sec9 8877', clientName: 'TestMCP' },
    });
    assert.equal(claimOk.status, 200);
    assert.equal(claimOk.json.ok, true);
    assert.equal(claimOk.json.sessionId, waiting.sessionId);
    assert.match(claimOk.json.sessionToken, /^[0-9a-f]{64}$/);
    assert.deepEqual(claimOk.json.deviceMeta, { model: 'Lynk05' });

    await dev.close();
  } finally {
    await relay.close();
  }
});

// ============================================================================
// 3. register_pair, validation, conflict, refresh_pair & extend_ttl
// ============================================================================
test('register_pair validation, conflict detection, refresh_pair invalidates old code, and extend_ttl caps at 7200s', async () => {
  const relay = createRelayServer({ host: '127.0.0.1', port: 0, quiet: true });
  const { port } = await relay.listen();
  try {
    const dev1 = await connectDevice(port);
    const dev2 = await connectDevice(port);

    // Short code rejected
    dev1.send({ type: 'register_pair', pairCode: 'A1-B2' });
    const errShort = await dev1.nextMessage((m) => m.type === 'error');
    assert.equal(errShort.error, 'invalid_pair_code');

    // Valid register with ttl clamped from 10s -> >= 60s
    const beforeReg = Date.now();
    dev1.send({ type: 'register_pair', pairCode: 'k7m9-p4x2', ttlSec: 10, deviceMeta: { car: '05-820A' } });
    const w1 = await dev1.nextMessage((m) => m.type === 'waiting_pair');
    assert.match(w1.sessionId, /^s_[0-9a-f]{16}$/);
    assert.ok(w1.expiresAt >= beforeReg + 59_000, 'ttlSec should clamp to min 60s');

    // Second device trying same pair code gets conflict
    dev2.send({ type: 'register_pair', pairCode: 'K7M9P4X2', ttlSec: 1800 });
    const errConflict = await dev2.nextMessage((m) => m.type === 'error');
    assert.equal(errConflict.error, 'pair_code_conflict');

    // extend_ttl extends expiresAt and caps at 7200s
    dev1.send({ type: 'extend_ttl', ttlSec: 99999 });
    const ext = await dev1.nextMessage((m) => m.type === 'ttl_extended');
    assert.equal(ext.sessionId, w1.sessionId);
    assert.ok(ext.expiresAt > w1.expiresAt);
    assert.ok(ext.expiresAt <= Date.now() + 7200 * 1000 + 500);

    // refresh_pair invalidates old code immediately
    dev1.send({ type: 'refresh_pair', pairCode: 'NEW8-CODE', ttlSec: 1800 });
    const w2 = await dev1.nextMessage((m) => m.type === 'waiting_pair');
    assert.equal(w2.sessionId, w1.sessionId);

    const claimOld = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      body: { pairCode: 'K7M9-P4X2' },
    });
    assert.equal(claimOld.status, 404);
    assert.equal(claimOld.json.error, 'pair_code_not_found');

    const claimNew = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      body: { pairCode: 'new8-code', clientName: 'AI-MCP' },
    });
    assert.equal(claimNew.status, 200);
    assert.equal(claimNew.json.sessionId, w1.sessionId);

    const peerPaired = await dev1.nextMessage((m) => m.type === 'peer_paired');
    assert.equal(peerPaired.sessionId, w1.sessionId);
    assert.equal(peerPaired.clientName, 'AI-MCP');
    assert.equal(peerPaired.peerAddr, '127.0.0.1');

    // refresh_pair forbidden once paired
    dev1.send({ type: 'refresh_pair', pairCode: 'CANT-RFRS' });
    const errRefreshPaired = await dev1.nextMessage((m) => m.type === 'error');
    assert.equal(errRefreshPaired.error, 'already_paired');

    await dev1.close();
    await dev2.close();
  } finally {
    await relay.close();
  }
});

// ============================================================================
// 4. Atomic one-time claim & duplicate claim -> 410
// ============================================================================
test('pair/claim consumes pairCode atomically; concurrent & subsequent duplicate claims return 410', async () => {
  const relay = createRelayServer({ host: '127.0.0.1', port: 0, quiet: true });
  const { port } = await relay.listen();
  try {
    const dev = await connectDevice(port);
    dev.send({ type: 'register_pair', pairCode: 'ONCE-7788', ttlSec: 1800, deviceMeta: { uid: 1000 } });
    const waiting = await dev.nextMessage((m) => m.type === 'waiting_pair');

    const hWaiting = await httpRequest({ port, path: '/health' });
    assert.equal(hWaiting.json.waiting, 1);
    assert.equal(hWaiting.json.paired, 0);

    // 5 concurrent claims on the exact same code
    const results = await Promise.all(
      Array.from({ length: 5 }, (_, i) =>
        httpRequest({
          port,
          method: 'POST',
          path: '/api/pair/claim',
          body: { pairCode: 'ONCE-7788', clientName: `Client-${i}` },
        })
      )
    );

    const winners = results.filter((r) => r.status === 200);
    const losers = results.filter((r) => r.status === 410);
    assert.equal(winners.length, 1, 'Exactly one concurrent claim must win');
    assert.equal(losers.length, 4, 'All losing concurrent claims must receive 410');
    for (const l of losers) {
      assert.equal(l.json.ok, false);
      assert.equal(l.json.error, 'already_claimed');
    }

    // Sequential repeat claim also returns 410
    const repeat = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      body: { pairCode: 'once7788', clientName: 'LateClient' },
    });
    assert.equal(repeat.status, 410);
    assert.equal(repeat.json.error, 'already_claimed');

    // Device gets peer_paired
    const pairedMsg = await dev.nextMessage((m) => m.type === 'peer_paired');
    assert.equal(pairedMsg.sessionId, waiting.sessionId);

    const hPaired = await httpRequest({ port, path: '/health' });
    assert.equal(hPaired.json.waiting, 0);
    assert.equal(hPaired.json.paired, 1);

    await dev.close();
  } finally {
    await relay.close();
  }
});

// ============================================================================
// 5. Brute-force protection (429 per IP & per waiting session)
// ============================================================================
test('5 consecutive invalid pair codes trigger 429 rate limiting per IP and pair_locked per sessionId', async () => {
  const relay = createRelayServer({
    host: '127.0.0.1',
    port: 0,
    trustProxy: true,
    quiet: true,
  });
  const { port } = await relay.listen();
  try {
    const dev = await connectDevice(port);
    dev.send({ type: 'register_pair', pairCode: 'REAL-9999', ttlSec: 1800 });
    const waiting = await dev.nextMessage((m) => m.type === 'waiting_pair');

    // 5a: Same IP sends 4 wrong codes -> 404, 5th wrong code -> 429, 6th even with REAL code -> 429
    for (let i = 1; i <= 4; i++) {
      const r = await httpRequest({
        port,
        method: 'POST',
        path: '/api/pair/claim',
        headers: { 'X-Forwarded-For': '203.0.113.10' },
        body: { pairCode: `BAD0-000${i}` },
      });
      assert.equal(r.status, 404, `Attempt ${i} should be 404`);
    }

    const r5 = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      headers: { 'X-Forwarded-For': '203.0.113.10' },
      body: { pairCode: 'BAD0-0005' },
    });
    assert.equal(r5.status, 429);
    assert.equal(r5.json.error, 'rate_limited');
    assert.ok(Number(r5.headers['retry-after']) >= 1);

    const r6Real = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      headers: { 'X-Forwarded-For': '203.0.113.10' },
      body: { pairCode: 'REAL-9999' },
    });
    assert.equal(r6Real.status, 429, 'Locked IP must remain blocked even with valid pair code');

    // 5b: Targeted brute-force across 5 different IPs against same waiting sessionId -> pair_locked + 429
    for (let i = 1; i <= 4; i++) {
      const r = await httpRequest({
        port,
        method: 'POST',
        path: '/api/pair/claim',
        headers: { 'X-Forwarded-For': `198.51.100.${i}` },
        body: { pairCode: `WRNG-000${i}`, sessionId: waiting.sessionId },
      });
      assert.equal(r.status, 404);
    }

    const lockRes = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      headers: { 'X-Forwarded-For': '198.51.100.5' },
      body: { pairCode: 'WRNG-0005', sessionId: waiting.sessionId },
    });
    assert.equal(lockRes.status, 429);
    assert.equal(lockRes.json.error, 'pair_locked');

    const lockMsg = await dev.nextMessage((m) => m.type === 'pair_locked');
    assert.equal(lockMsg.sessionId, waiting.sessionId);
    assert.equal(lockMsg.reason, 'too_many_failed_attempts');

    // Original code is now invalidated even from a clean IP
    const afterLock = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      headers: { 'X-Forwarded-For': '198.51.100.99' },
      body: { pairCode: 'REAL-9999' },
    });
    assert.equal(afterLock.status, 404);

    await dev.close();
  } finally {
    await relay.close();
  }
});

// ============================================================================
// 6. Token auth (401), concurrent RPC multiplexing, and screenshot passthrough
// ============================================================================
test('Bearer token validation (401), concurrent out-of-order RPC multiplexing, and binary /screenshot', async () => {
  const relay = createRelayServer({ host: '127.0.0.1', port: 0, quiet: true });
  const { port } = await relay.listen();
  try {
    const dev = await connectDevice(port);
    dev.send({ type: 'register_pair', pairCode: 'RPCS-2026', ttlSec: 1800 });
    await dev.nextMessage((m) => m.type === 'waiting_pair');

    const claim = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      body: { pairCode: 'RPCS-2026', clientName: 'MCP-Concurrent' },
    });
    assert.equal(claim.status, 200);
    const { sessionId, sessionToken } = claim.json;
    await dev.nextMessage((m) => m.type === 'peer_paired');

    // Missing token -> 401
    const noToken = await httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${sessionId}/rpc`,
      body: { method: 'device.ping' },
    });
    assert.equal(noToken.status, 401);

    // Wrong token -> 401
    const badToken = await httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${sessionId}/rpc`,
      headers: { Authorization: 'Bearer 0000000000000000000000000000000000000000000000000000000000000000' },
      body: { method: 'device.ping' },
    });
    assert.equal(badToken.status, 401);

    // Attach mock device RPC handler with out-of-order delays & screenshot support
    const samplePngBytes = Buffer.from([
      0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
      0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52,
    ]);
    let capturedScreenshotParams = null;

    dev.ws.on('message', (raw) => {
      const msg = JSON.parse(raw.toString('utf8'));
      if (msg.type !== 'rpc_request') return;

      if (msg.method === 'echo.delayed') {
        const delayMs = msg.params.delayMs || 0;
        setTimeout(() => {
          if (msg.params.shouldFail) {
            dev.send({ type: 'rpc_response', reqId: msg.reqId, ok: false, error: `fail_${msg.params.idx}` });
          } else {
            dev.send({
              type: 'rpc_response',
              reqId: msg.reqId,
              ok: true,
              result: { idx: msg.params.idx, echoed: msg.params.tag },
            });
          }
        }, delayMs);
      } else if (msg.method === 'screen.capture') {
        capturedScreenshotParams = msg.params;
        dev.send({
          type: 'rpc_response',
          reqId: msg.reqId,
          ok: true,
          result: {
            mime: 'image/png',
            format: 'png',
            dataBase64: samplePngBytes.toString('base64'),
            width: 960,
            height: 540,
            capturePath: 'surface_control',
          },
        });
      }
    });

    // Fire 10 concurrent RPCs with reverse delays so responses come back out-of-order
    const rpcPromises = Array.from({ length: 10 }, (_, idx) =>
      httpRequest({
        port,
        method: 'POST',
        path: `/api/sessions/${sessionId}/rpc`,
        headers: { Authorization: `Bearer ${sessionToken}` },
        body: {
          method: 'echo.delayed',
          params: { idx, tag: `msg-${idx}`, delayMs: (10 - idx) * 15, shouldFail: idx === 7 },
          timeoutMs: 5000,
        },
      })
    );

    const rpcResponses = await Promise.all(rpcPromises);
    for (let idx = 0; idx < 10; idx++) {
      const res = rpcResponses[idx];
      assert.equal(res.status, 200);
      if (idx === 7) {
        assert.equal(res.json.ok, false);
        assert.equal(res.json.error, 'fail_7');
      } else {
        assert.equal(res.json.ok, true);
        assert.equal(res.json.result.idx, idx);
        assert.equal(res.json.result.echoed, `msg-${idx}`);
      }
    }

    // Binary GET /screenshot passthrough
    const shot = await httpRequest({
      port,
      method: 'GET',
      path: `/api/sessions/${sessionId}/screenshot?scale=0.5&format=png&quality=80&displayId=0&method=surface_control`,
      headers: { Authorization: `Bearer ${sessionToken}` },
    });
    assert.equal(shot.status, 200);
    assert.equal(shot.headers['content-type'], 'image/png');
    assert.equal(shot.headers['x-image-width'], '960');
    assert.equal(shot.headers['x-image-height'], '540');
    assert.equal(Buffer.compare(shot.body, samplePngBytes), 0);
    assert.deepEqual(capturedScreenshotParams, {
      scale: 0.5,
      format: 'png',
      quality: 80,
      displayId: 0,
      method: 'surface_control',
    });

    await dev.close();
  } finally {
    await relay.close();
  }
});

// ============================================================================
// 7. RPC timeout -> 504
// ============================================================================
test('RPC timeout returns 504 and leaves session healthy for subsequent calls', async () => {
  const relay = createRelayServer({ host: '127.0.0.1', port: 0, quiet: true });
  const { port } = await relay.listen();
  try {
    const dev = await connectDevice(port);
    dev.send({ type: 'register_pair', pairCode: 'TIME-OUT1', ttlSec: 1800 });
    await dev.nextMessage((m) => m.type === 'waiting_pair');

    const claim = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      body: { pairCode: 'TIME-OUT1' },
    });
    const { sessionId, sessionToken } = claim.json;
    await dev.nextMessage((m) => m.type === 'peer_paired');

    dev.ws.on('message', (raw) => {
      const msg = JSON.parse(raw.toString('utf8'));
      if (msg.type === 'rpc_request' && msg.method === 'fast.ping') {
        dev.send({ type: 'rpc_response', reqId: msg.reqId, ok: true, result: { pong: true } });
      }
      // intentionally ignore 'hang.forever'
    });

    const t0 = Date.now();
    const timedOut = await httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${sessionId}/rpc`,
      headers: { Authorization: `Bearer ${sessionToken}` },
      body: { method: 'hang.forever', params: {}, timeoutMs: 1000 },
    });
    const elapsed = Date.now() - t0;
    assert.equal(timedOut.status, 504);
    assert.equal(timedOut.json.ok, false);
    assert.equal(timedOut.json.error, 'rpc_timeout');
    assert.ok(elapsed >= 900 && elapsed < 3000, `Expected ~1000ms timeout, got ${elapsed}ms`);

    // Subsequent call still works
    const okRes = await httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${sessionId}/rpc`,
      headers: { Authorization: `Bearer ${sessionToken}` },
      body: { method: 'fast.ping', timeoutMs: 2000 },
    });
    assert.equal(okRes.status, 200);
    assert.equal(okRes.json.ok, true);
    assert.deepEqual(okRes.json.result, { pong: true });
    assert.ok(typeof okRes.json.expiresAt === 'number' && okRes.json.expiresAt > Date.now());
    assert.equal(okRes.headers['x-session-expires-at'], String(okRes.json.expiresAt));

    await dev.close();
  } finally {
    await relay.close();
  }
});

// ============================================================================
// 8. Client disconnect notifies car and immediately makes subsequent calls 410
// ============================================================================
test('POST /disconnect notifies device, fails in-flight RPC with 410, and invalidates session immediately', async () => {
  const relay = createRelayServer({ host: '127.0.0.1', port: 0, quiet: true });
  const { port } = await relay.listen();
  try {
    const dev = await connectDevice(port);
    dev.send({ type: 'register_pair', pairCode: 'DISC-1122', ttlSec: 1800 });
    await dev.nextMessage((m) => m.type === 'waiting_pair');

    const claim = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      body: { pairCode: 'DISC-1122' },
    });
    const { sessionId, sessionToken } = claim.json;
    await dev.nextMessage((m) => m.type === 'peer_paired');

    // Start an in-flight RPC that waits
    const inflightRpcPromise = httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${sessionId}/rpc`,
      headers: { Authorization: `Bearer ${sessionToken}` },
      body: { method: 'long.op', timeoutMs: 10_000 },
    });

    // Wait until device receives the rpc_request
    const reqFrame = await dev.nextMessage((m) => m.type === 'rpc_request');
    assert.equal(reqFrame.method, 'long.op');

    // Now client disconnects
    const discRes = await httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${sessionId}/disconnect`,
      headers: { Authorization: `Bearer ${sessionToken}` },
    });
    assert.equal(discRes.status, 200);
    assert.deepEqual(discRes.json, { ok: true });

    // Device receives peer_disconnected
    const peerDisc = await dev.nextMessage((m) => m.type === 'peer_disconnected');
    assert.equal(peerDisc.reason, 'client_disconnect');

    // In-flight RPC immediately returns 410
    const inflightRes = await inflightRpcPromise;
    assert.equal(inflightRes.status, 410);

    // Subsequent RPC, screenshot, and disconnect all return 410
    const afterRpc = await httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${sessionId}/rpc`,
      headers: { Authorization: `Bearer ${sessionToken}` },
      body: { method: 'device.ping' },
    });
    assert.equal(afterRpc.status, 410);

    const afterShot = await httpRequest({
      port,
      method: 'GET',
      path: `/api/sessions/${sessionId}/screenshot`,
      headers: { Authorization: `Bearer ${sessionToken}` },
    });
    assert.equal(afterShot.status, 410);

    const afterDisc = await httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${sessionId}/disconnect`,
      headers: { Authorization: `Bearer ${sessionToken}` },
    });
    assert.equal(afterDisc.status, 410);

    const health = await httpRequest({ port, path: '/health' });
    assert.equal(health.json.waiting, 0);
    assert.equal(health.json.paired, 0);

    await dev.close();
  } finally {
    await relay.close();
  }
});

// ============================================================================
// 9. Device disconnect (explicit frame + abrupt WS drop) cleans up immediately
// ============================================================================
test('Device disconnect (device_disconnect frame and abrupt WS close) immediately cleans session and fails in-flight RPCs with 410', async () => {
  const relay = createRelayServer({ host: '127.0.0.1', port: 0, quiet: true });
  const { port } = await relay.listen();
  try {
    // 9a: Explicit device_disconnect frame
    const devA = await connectDevice(port);
    devA.send({ type: 'register_pair', pairCode: 'DEV1-AAAA', ttlSec: 1800 });
    await devA.nextMessage((m) => m.type === 'waiting_pair');

    const claimA = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      body: { pairCode: 'DEV1-AAAA' },
    });
    await devA.nextMessage((m) => m.type === 'peer_paired');

    const inflightA = httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${claimA.json.sessionId}/rpc`,
      headers: { Authorization: `Bearer ${claimA.json.sessionToken}` },
      body: { method: 'wait.here', timeoutMs: 10_000 },
    });
    await devA.nextMessage((m) => m.type === 'rpc_request');

    devA.send({ type: 'device_disconnect', reason: 'user_pressed_stop' });
    const resA = await inflightA;
    assert.equal(resA.status, 410);
    await devA.waitClose();

    const afterA = await httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${claimA.json.sessionId}/rpc`,
      headers: { Authorization: `Bearer ${claimA.json.sessionToken}` },
      body: { method: 'device.ping' },
    });
    assert.equal(afterA.status, 410);

    // 9b: Abrupt WS terminate while paired and RPC in-flight
    const devB = await connectDevice(port);
    devB.send({ type: 'register_pair', pairCode: 'DEV2-BBBB', ttlSec: 1800 });
    await devB.nextMessage((m) => m.type === 'waiting_pair');

    const claimB = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      body: { pairCode: 'DEV2-BBBB' },
    });
    await devB.nextMessage((m) => m.type === 'peer_paired');

    const inflightB = httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${claimB.json.sessionId}/rpc`,
      headers: { Authorization: `Bearer ${claimB.json.sessionToken}` },
      body: { method: 'wait.abrupt', timeoutMs: 10_000 },
    });
    await devB.nextMessage((m) => m.type === 'rpc_request');

    devB.ws.terminate();
    const resB = await inflightB;
    assert.equal(resB.status, 410);

    // 9c: Waiting device closes WS -> pair code immediately gone
    const devC = await connectDevice(port);
    devC.send({ type: 'register_pair', pairCode: 'WAIT-DROP', ttlSec: 1800 });
    await devC.nextMessage((m) => m.type === 'waiting_pair');
    await devC.close();
    await sleep(30);

    const claimC = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      body: { pairCode: 'WAIT-DROP' },
    });
    assert.equal(claimC.status, 404);

    const health = await httpRequest({ port, path: '/health' });
    assert.equal(health.json.waiting, 0);
    assert.equal(health.json.paired, 0);
  } finally {
    await relay.close();
  }
});

// ============================================================================
// 10. Periodic expiry sweep sends session_expired and closes WS
// ============================================================================
test('Expired session sweep sends session_expired, closes WS, and invalidates session', async () => {
  const relay = createRelayServer({
    host: '127.0.0.1',
    port: 0,
    minSessionTtlSec: 0.1,
    cleanupIntervalMs: 60,
    quiet: true,
  });
  const { port } = await relay.listen();
  try {
    const dev = await connectDevice(port);
    dev.send({ type: 'register_pair', pairCode: 'EXPI-RE01', ttlSec: 0.2 });
    const waiting = await dev.nextMessage((m) => m.type === 'waiting_pair');

    const claim = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      body: { pairCode: 'EXPI-RE01' },
    });
    assert.equal(claim.status, 200);
    await dev.nextMessage((m) => m.type === 'peer_paired');

    const expiredMsg = await dev.nextMessage((m) => m.type === 'session_expired', 2000);
    assert.equal(expiredMsg.sessionId, waiting.sessionId);

    const closeInfo = await dev.waitClose(2000);
    assert.equal(closeInfo.code, 4001);

    const afterExp = await httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${claim.json.sessionId}/rpc`,
      headers: { Authorization: `Bearer ${claim.json.sessionToken}` },
      body: { method: 'device.ping' },
    });
    assert.equal(afterExp.status, 410);

    const health = await httpRequest({ port, path: '/health' });
    assert.equal(health.json.waiting, 0);
    assert.equal(health.json.paired, 0);
  } finally {
    await relay.close();
  }
});

// ============================================================================
// 11. Pure HTTPS long-polling transport end-to-end (CDN / no-WSS compatible)
// ============================================================================
test('HTTP long-polling device transport supports register, refresh, extend, pair, RPC, and disconnect', async () => {
  const SECRET = 'https-only-secret-01';
  const relay = createRelayServer({
    host: '127.0.0.1',
    port: 0,
    accessSecret: SECRET,
    quiet: true,
  });
  const { port } = await relay.listen();
  try {
    // /health advertises both ws and http transports
    const health0 = await httpRequest({ port, path: '/health' });
    assert.equal(health0.status, 200);
    assert.deepEqual(health0.json.transports, ['ws', 'http']);

    // Missing/wrong secret rejected with 401
    const regFail = await httpRequest({
      port,
      method: 'POST',
      path: '/api/device/register',
      body: { pairCode: 'HTTP-1234', ttlSec: 600 },
    });
    assert.equal(regFail.status, 401);

    // Register via pure HTTP
    const reg = await httpRequest({
      port,
      method: 'POST',
      path: '/api/device/register',
      headers: { 'X-Relay-Secret': SECRET },
      body: { pairCode: 'HTTP-1234', ttlSec: 600, deviceMeta: { model: 'Lynkco-05' } },
    });
    assert.equal(reg.status, 200);
    assert.equal(reg.json.ok, true);
    assert.ok(reg.json.sessionId);
    assert.ok(reg.json.deviceToken);
    const { sessionId, deviceToken } = reg.json;
    const devHeaders = { Authorization: `Bearer ${deviceToken}` };

    // Refresh pair code + extend TTL
    const ref = await httpRequest({
      port,
      method: 'POST',
      path: '/api/device/refresh',
      headers: devHeaders,
      body: { sessionId, pairCode: 'HTTP-5678', ttlSec: 900 },
    });
    assert.equal(ref.status, 200);

    const ext = await httpRequest({
      port,
      method: 'POST',
      path: '/api/device/extend',
      headers: devHeaders,
      body: { sessionId, ttlSec: 300 },
    });
    assert.equal(ext.status, 200);
    assert.ok(ext.json.expiresAt >= ref.json.expiresAt);

    // Start long-poll BEFORE PC claims pair code; claim must wake poll immediately
    const pollPairPromise = httpRequest({
      port,
      method: 'POST',
      path: '/api/device/poll',
      headers: devHeaders,
      body: { sessionId, waitMs: 5000 },
    });

    await new Promise((r) => setTimeout(r, 40));
    const claim = await httpRequest({
      port,
      method: 'POST',
      path: '/api/pair/claim',
      headers: { 'X-Relay-Secret': SECRET },
      body: { pairCode: 'HTTP-5678', clientName: 'CDN-PC' },
    });
    assert.equal(claim.status, 200);
    assert.equal(claim.json.sessionId, sessionId);
    const pcHeaders = { Authorization: `Bearer ${claim.json.sessionToken}` };

    const pollPairRes = await pollPairPromise;
    assert.equal(pollPairRes.status, 200);
    assert.equal(pollPairRes.json.events.length, 1);
    assert.equal(pollPairRes.json.events[0].type, 'peer_paired');
    assert.equal(pollPairRes.json.events[0].clientName, 'CDN-PC');

    // PC sends RPC -> device receives via poll -> device posts reply -> PC receives result
    const pollRpcPromise = httpRequest({
      port,
      method: 'POST',
      path: '/api/device/poll',
      headers: devHeaders,
      body: { sessionId, waitMs: 5000 },
    });

    await new Promise((r) => setTimeout(r, 30));
    const pcRpcPromise = httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${sessionId}/rpc`,
      headers: pcHeaders,
      body: { method: 'device.info', params: { full: true }, timeoutMs: 5000 },
    });

    const pollRpcRes = await pollRpcPromise;
    assert.equal(pollRpcRes.status, 200);
    assert.equal(pollRpcRes.json.events.length, 1);
    const rpcEvt = pollRpcRes.json.events[0];
    assert.equal(rpcEvt.type, 'rpc_request');
    assert.equal(rpcEvt.method, 'device.info');

    const replyRes = await httpRequest({
      port,
      method: 'POST',
      path: '/api/device/reply',
      headers: devHeaders,
      body: { sessionId, reqId: rpcEvt.reqId, ok: true, result: { model: 'Lynkco-05', transport: 'http' } },
    });
    assert.equal(replyRes.status, 200);

    const pcRpcRes = await pcRpcPromise;
    assert.equal(pcRpcRes.status, 200);
    assert.equal(pcRpcRes.json.ok, true);
    assert.equal(pcRpcRes.json.result.transport, 'http');

    // PC disconnects -> parked device poll receives peer_disconnected & session gone
    const pollDiscPromise = httpRequest({
      port,
      method: 'POST',
      path: '/api/device/poll',
      headers: devHeaders,
      body: { sessionId, waitMs: 5000 },
    });
    await new Promise((r) => setTimeout(r, 30));
    const disc = await httpRequest({
      port,
      method: 'POST',
      path: `/api/sessions/${sessionId}/disconnect`,
      headers: pcHeaders,
      body: {},
    });
    assert.equal(disc.status, 200);

    const pollDiscRes = await pollDiscPromise;
    assert.equal(pollDiscRes.status, 200);
    assert.equal(pollDiscRes.json.events[0].type, 'peer_disconnected');

    // Subsequent poll returns 410 session_gone
    const afterPoll = await httpRequest({
      port,
      method: 'POST',
      path: '/api/device/poll',
      headers: devHeaders,
      body: { sessionId, waitMs: 0 },
    });
    assert.equal(afterPoll.status, 410);
  } finally {
    await relay.close();
  }
});

// ============================================================================
// Runner
// ============================================================================
async function main() {
  let passed = 0;
  let failed = 0;
  const tStart = Date.now();

  console.log(`Running ${tests.length} relay integration tests (Node ${process.version})...\n`);

  for (const { name, fn } of tests) {
    const t0 = Date.now();
    try {
      await fn();
      passed += 1;
      console.log(`  [PASS] ${name} (${Date.now() - t0}ms)`);
    } catch (err) {
      failed += 1;
      console.error(`  [FAIL] ${name} (${Date.now() - t0}ms)`);
      console.error(`         ${err.stack || err.message}`);
    }
  }

  console.log(`\nSummary: ${passed}/${tests.length} passed, ${failed} failed in ${Date.now() - tStart}ms`);
  process.exit(failed > 0 ? 1 : 0);
}

main();
