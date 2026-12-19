import http from 'http';
import crypto from 'crypto';
import fs from 'fs';
import path from 'path';
import { fileURLToPath } from 'url';
import { WebSocketServer, WebSocket } from 'ws';

const DEFAULT_HOST = '0.0.0.0';
const DEFAULT_PORT = 18754;
const DEFAULT_MAX_PAYLOAD_BYTES = 16 * 1024 * 1024; // 16 MiB
const DEFAULT_WS_PING_INTERVAL_MS = 25_000;
const DEFAULT_CLEANUP_INTERVAL_MS = 5_000;
const DEFAULT_RATE_LIMIT_WINDOW_MS = 5 * 60 * 1000; // 5 minutes
const DEFAULT_RATE_LIMIT_MAX_FAILURES = 5;
const DEFAULT_CLAIMED_CODE_TTL_MS = 30 * 60 * 1000; // 30 minutes
const MIN_SESSION_TTL_SEC = 60;
const MAX_SESSION_TTL_SEC = 7200;
const MIN_RPC_TIMEOUT_MS = 1000;
const MAX_RPC_TIMEOUT_MS = 120_000;
const DEFAULT_RPC_TIMEOUT_MS = 30_000;
/** 免费公共中继默认并发上限；0 表示不限制（本地调试可设 0） */
const DEFAULT_MAX_SESSIONS = 100;
const DEFAULT_MAX_SESSIONS_PER_IP = 5;
const DEFAULT_MAX_WS_PER_IP = 5;
const DEFAULT_HTTP_POLL_WAIT_MS = 20_000;
const MAX_HTTP_POLL_WAIT_MS = 25_000;
const DEFAULT_HTTP_DEVICE_TIMEOUT_MS = 60_000;
const MAX_HTTP_EVENT_QUEUE = 256;

function envInt(name, fallback) {
  const raw = process.env[name];
  if (raw === undefined || raw === '') return fallback;
  const n = Number(raw);
  if (!Number.isFinite(n)) return fallback;
  return Math.max(0, Math.floor(n));
}

function resolveCapacityLimit(optionsValue, envName, fallback) {
  if (optionsValue !== undefined && optionsValue !== null && optionsValue !== '') {
    const n = Number(optionsValue);
    if (!Number.isFinite(n)) return fallback;
    return Math.max(0, Math.floor(n));
  }
  return envInt(envName, fallback);
}

export function normalizePairCode(raw) {
  if (typeof raw !== 'string') return '';
  return raw.replace(/[-\s]+/g, '').toUpperCase();
}

function isValidPairCode(normalized) {
  return normalized.length >= 6 && normalized.length <= 64 && /^[A-Z0-9_]+$/.test(normalized);
}

function clamp(val, min, max) {
  if (!Number.isFinite(val)) return min;
  return Math.min(max, Math.max(min, val));
}

function safeEqual(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const hashA = crypto.createHash('sha256').update(a, 'utf8').digest();
  const hashB = crypto.createHash('sha256').update(b, 'utf8').digest();
  const hashMatch = crypto.timingSafeEqual(hashA, hashB);
  const bufA = Buffer.from(a, 'utf8');
  const bufB = Buffer.from(b, 'utf8');
  if (bufA.length !== bufB.length) return false;
  return hashMatch && crypto.timingSafeEqual(bufA, bufB);
}

function sanitizeClientName(raw) {
  if (typeof raw !== 'string') return 'AI-MCP';
  const trimmed = raw.trim().slice(0, 64);
  return trimmed.length > 0 ? trimmed : 'AI-MCP';
}

function getHeaderSingle(headers, name) {
  const val = headers[name.toLowerCase()];
  if (Array.isArray(val)) return val[0] ?? '';
  return typeof val === 'string' ? val : '';
}

function normalizeIp(ip) {
  if (!ip || typeof ip !== 'string') return 'unknown';
  const trimmed = ip.trim();
  if (trimmed.startsWith('::ffff:')) {
    return trimmed.slice(7);
  }
  return trimmed || 'unknown';
}

function extractBearerToken(req) {
  const auth = getHeaderSingle(req.headers, 'authorization').trim();
  if (!auth) return null;
  const match = /^Bearer\s+(\S+)$/i.exec(auth);
  return match ? match[1] : null;
}

function sendJson(res, statusCode, payload, extraHeaders = {}) {
  if (res.writableEnded || res.destroyed) return;
  const body = Buffer.from(JSON.stringify(payload), 'utf8');
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': String(body.length),
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff',
    ...extraHeaders,
  });
  res.end(body);
}

function readJsonBody(req, maxBytes) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let totalBytes = 0;
    let settled = false;

    const finishErr = (status, errorCode) => {
      if (settled) return;
      settled = true;
      const err = new Error(errorCode);
      err.status = status;
      err.errorCode = errorCode;
      reject(err);
    };

    req.on('data', (chunk) => {
      if (settled) return;
      totalBytes += chunk.length;
      if (totalBytes > maxBytes) {
        finishErr(413, 'payload_too_large');
        req.pause();
        return;
      }
      chunks.push(chunk);
    });

    req.on('end', () => {
      if (settled) return;
      settled = true;
      const raw = Buffer.concat(chunks).toString('utf8').trim();
      if (!raw) {
        resolve({});
        return;
      }
      try {
        const parsed = JSON.parse(raw);
        if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
          const err = new Error('invalid_json');
          err.status = 400;
          err.errorCode = 'invalid_json';
          reject(err);
          return;
        }
        resolve(parsed);
      } catch {
        const err = new Error('invalid_json');
        err.status = 400;
        err.errorCode = 'invalid_json';
        reject(err);
      }
    });

    req.on('aborted', () => finishErr(400, 'request_aborted'));
    req.on('error', () => finishErr(400, 'request_error'));
  });
}

function sendWsJson(ws, payload) {
  if (!ws || ws.readyState !== WebSocket.OPEN) return false;
  try {
    ws.send(JSON.stringify(payload));
    return true;
  } catch {
    return false;
  }
}

export function createRelayServer(options = {}) {
  const host = options.host ?? process.env.HOST ?? DEFAULT_HOST;
  const port = options.port !== undefined
    ? Number(options.port)
    : (process.env.PORT !== undefined && process.env.PORT !== '' ? Number(process.env.PORT) : DEFAULT_PORT);
  const accessSecret = options.accessSecret !== undefined
    ? String(options.accessSecret)
    : String(process.env.RELAY_ACCESS_SECRET || '');
  const maxPayloadBytes = options.maxPayloadBytes ?? DEFAULT_MAX_PAYLOAD_BYTES;
  const wsPingIntervalMs = options.wsPingIntervalMs ?? DEFAULT_WS_PING_INTERVAL_MS;
  const cleanupIntervalMs = options.cleanupIntervalMs ?? DEFAULT_CLEANUP_INTERVAL_MS;
  const rateLimitWindowMs = options.rateLimitWindowMs ?? DEFAULT_RATE_LIMIT_WINDOW_MS;
  const rateLimitMaxFailures = options.rateLimitMaxFailures ?? DEFAULT_RATE_LIMIT_MAX_FAILURES;
  const claimedCodeTtlMs = options.claimedCodeTtlMs ?? DEFAULT_CLAIMED_CODE_TTL_MS;
  const minSessionTtlSec = options.minSessionTtlSec ?? MIN_SESSION_TTL_SEC;
  const maxSessionTtlSec = options.maxSessionTtlSec ?? MAX_SESSION_TTL_SEC;
  const minRpcTimeoutMs = options.minRpcTimeoutMs ?? MIN_RPC_TIMEOUT_MS;
  const maxRpcTimeoutMs = options.maxRpcTimeoutMs ?? MAX_RPC_TIMEOUT_MS;
  const trustProxy = options.trustProxy !== undefined
    ? Boolean(options.trustProxy)
    : (process.env.TRUST_PROXY === '1' || process.env.TRUST_PROXY === 'true');
  const maxSessions = resolveCapacityLimit(
    options.maxSessions,
    'MAX_SESSIONS',
    DEFAULT_MAX_SESSIONS
  );
  const maxSessionsPerIp = resolveCapacityLimit(
    options.maxSessionsPerIp,
    'MAX_SESSIONS_PER_IP',
    DEFAULT_MAX_SESSIONS_PER_IP
  );
  const maxWsPerIp = resolveCapacityLimit(
    options.maxWsPerIp,
    'MAX_WS_PER_IP',
    DEFAULT_MAX_WS_PER_IP
  );
  // 空闲 WS 总上限：默认与 MAX_SESSIONS 对齐；可单独抬高以便会话满时仍能连上并收到 capacity_full
  const maxWsTotal = resolveCapacityLimit(
    options.maxWsTotal,
    'MAX_WS_TOTAL',
    maxSessions > 0 ? maxSessions : DEFAULT_MAX_SESSIONS
  );
  const httpDeviceTimeoutMs = clamp(
    options.httpDeviceTimeoutMs !== undefined
      ? Number(options.httpDeviceTimeoutMs)
      : envInt('HTTP_DEVICE_TIMEOUT_MS', DEFAULT_HTTP_DEVICE_TIMEOUT_MS),
    5_000,
    300_000
  );
  const quiet = Boolean(options.quiet);
  const logger = options.logger ?? ((level, msg, meta) => {
    if (quiet) return;
    const ts = new Date().toISOString();
    const extra = meta ? ` ${JSON.stringify(meta)}` : '';
    const line = `[${ts}] [${level}] ${msg}${extra}`;
    if (level === 'error') {
      console.error(line);
    } else {
      console.log(line);
    }
  });

  const startedAt = Date.now();

  /** @type {Map<string, object>} */
  const sessionsById = new Map();
  /** @type {Map<string, object>} */
  const waitingByPairCode = new Map();
  /** @type {Map<string, { claimedAt: number, expiresAt: number }>} */
  const claimedCodes = new Map();
  /** @type {Map<string, { timestamps: number[], lockedUntil: number }>} */
  const ipFailures = new Map();
  /** @type {WeakMap<WebSocket, object>} */
  const wsToSession = new WeakMap();

  function getClientIp(req) {
    if (trustProxy) {
      const xff = getHeaderSingle(req.headers, 'x-forwarded-for');
      if (xff) {
        const first = xff.split(',')[0];
        if (first && first.trim()) return normalizeIp(first);
      }
      const realIp = getHeaderSingle(req.headers, 'x-real-ip');
      if (realIp) return normalizeIp(realIp);
    }
    return normalizeIp(req.socket?.remoteAddress || '');
  }

  function checkRelaySecret(req) {
    if (!accessSecret) return true;
    const provided = getHeaderSingle(req.headers, 'x-relay-secret');
    return safeEqual(provided, accessSecret);
  }

  function countSessionsForIp(ip) {
    let count = 0;
    for (const session of sessionsById.values()) {
      if (session.clientIp === ip) count += 1;
    }
    return count;
  }

  function countWsForIp(ip) {
    let count = 0;
    for (const client of wss.clients) {
      if (client.clientIp === ip) count += 1;
    }
    return count;
  }

  function getStats() {
    let waiting = 0;
    let paired = 0;
    for (const session of sessionsById.values()) {
      if (session.state === 'waiting') waiting += 1;
      else if (session.state === 'paired') paired += 1;
    }
    return {
      waiting,
      paired,
      sessions: waiting + paired,
      maxSessions,
      uptimeSec: Math.floor((Date.now() - startedAt) / 1000),
      transports: ['ws', 'http'],
    };
  }

  function isDeviceConnected(session) {
    if (!session || session.destroyed) return false;
    if (session.transport === 'http') {
      return (Date.now() - session.lastSeenAt) < httpDeviceTimeoutMs;
    }
    return Boolean(session.ws && session.ws.readyState === WebSocket.OPEN);
  }

  function settleHttpPollWaiter(session, payload) {
    if (!session || !session.pollWaiter) return false;
    const waiter = session.pollWaiter;
    session.pollWaiter = null;
    clearTimeout(waiter.timer);
    if (waiter.cleanup) waiter.cleanup();
    sendJson(waiter.res, 200, payload);
    return true;
  }

  function pushToDevice(session, payload) {
    if (!session || session.destroyed) return false;
    if (session.transport === 'http') {
      if (session.pollWaiter) {
        return settleHttpPollWaiter(session, {
          ok: true,
          events: [payload],
          expiresAt: session.expiresAt,
        });
      }
      if (!Array.isArray(session.eventQueue)) {
        session.eventQueue = [];
      }
      if (session.eventQueue.length >= MAX_HTTP_EVENT_QUEUE) {
        session.eventQueue.shift();
      }
      session.eventQueue.push(payload);
      return true;
    }
    return sendWsJson(session.ws, payload);
  }

  function rejectUpgrade(socket, statusCode, statusText, errorCode) {
    const body = JSON.stringify({ ok: false, error: errorCode });
    socket.write(
      `HTTP/1.1 ${statusCode} ${statusText}\r\n`
      + 'Content-Type: application/json; charset=utf-8\r\n'
      + `Content-Length: ${Buffer.byteLength(body)}\r\n`
      + 'Connection: close\r\n\r\n'
      + body
    );
    socket.destroy();
  }

  function failPendingRpcs(session, reason) {
    for (const [reqId, pending] of session.pendingRpcs.entries()) {
      clearTimeout(pending.timer);
      session.pendingRpcs.delete(reqId);
      const err = new Error(reason || 'session_closed');
      err.status = 410;
      err.errorCode = reason || 'session_closed';
      pending.reject(err);
    }
  }

  function destroySession(session, reason) {
    if (!session || session.destroyed) return;
    session.destroyed = true;

    if (session.pairCode && waitingByPairCode.get(session.pairCode) === session) {
      waitingByPairCode.delete(session.pairCode);
    }
    if (sessionsById.get(session.sessionId) === session) {
      sessionsById.delete(session.sessionId);
    }
    if (session.ws && wsToSession.get(session.ws) === session) {
      wsToSession.delete(session.ws);
    }

    if (session.pollWaiter) {
      const queued = Array.isArray(session.eventQueue) ? session.eventQueue.splice(0) : [];
      settleHttpPollWaiter(session, {
        ok: true,
        closed: true,
        reason: reason || 'session_closed',
        events: queued,
      });
    }

    session.pairCode = null;
    session.sessionToken = null;
    session.deviceToken = null;
    if (Array.isArray(session.eventQueue)) {
      session.eventQueue.length = 0;
    }
    failPendingRpcs(session, reason || 'session_closed');
    logger('info', 'session_destroyed', {
      sessionId: session.sessionId,
      transport: session.transport || 'ws',
      reason: reason || 'closed',
    });
  }

  function expireSession(session) {
    if (!session || session.destroyed) return;
    pushToDevice(session, {
      type: 'session_expired',
      sessionId: session.sessionId,
      reason: 'expired',
    });
    const ws = session.ws;
    destroySession(session, 'session_expired');
    try {
      if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) {
        ws.close(4001, 'session_expired');
      }
    } catch {
      // ignore close errors
    }
  }

  function generateSessionId() {
    let id;
    do {
      id = `s_${crypto.randomBytes(8).toString('hex')}`;
    } while (sessionsById.has(id));
    return id;
  }

  function recordFailedAttempt(ip, targetSession) {
    const now = Date.now();

    let ipEntry = ipFailures.get(ip);
    if (!ipEntry) {
      ipEntry = { timestamps: [], lockedUntil: 0 };
      ipFailures.set(ip, ipEntry);
    }
    ipEntry.timestamps = ipEntry.timestamps.filter((t) => now - t < rateLimitWindowMs);
    ipEntry.timestamps.push(now);

    let ipLocked = false;
    let retryAfterSec = 0;
    if (ipEntry.timestamps.length >= rateLimitMaxFailures) {
      ipEntry.lockedUntil = now + rateLimitWindowMs;
      ipLocked = true;
      retryAfterSec = Math.max(1, Math.ceil(rateLimitWindowMs / 1000));
    }

    let sessionLocked = false;
    if (targetSession && !targetSession.destroyed && targetSession.state === 'waiting') {
      targetSession.failedAttempts += 1;
      if (targetSession.failedAttempts >= rateLimitMaxFailures) {
        if (targetSession.pairCode && waitingByPairCode.get(targetSession.pairCode) === targetSession) {
          waitingByPairCode.delete(targetSession.pairCode);
        }
        targetSession.pairCode = null;
        sessionLocked = true;
        pushToDevice(targetSession, {
          type: 'pair_locked',
          sessionId: targetSession.sessionId,
          reason: 'too_many_failed_attempts',
        });
        logger('warn', 'pair_session_locked', { sessionId: targetSession.sessionId });
      }
    }

    return { ipLocked, sessionLocked, retryAfterSec };
  }

  function checkIpRateLimit(ip) {
    const entry = ipFailures.get(ip);
    if (!entry) return null;
    const now = Date.now();
    if (entry.lockedUntil > now) {
      return Math.max(1, Math.ceil((entry.lockedUntil - now) / 1000));
    }
    return null;
  }

  function dispatchRpc(session, method, params, timeoutMs, res) {
    return new Promise((resolve, reject) => {
      if (!session || session.destroyed || session.state !== 'paired' || !isDeviceConnected(session)) {
        const err = new Error('session_closed');
        err.status = 410;
        err.errorCode = 'session_closed';
        reject(err);
        return;
      }

      const reqId = `r_${crypto.randomBytes(8).toString('hex')}`;
      const effectiveTimeout = clamp(Number(timeoutMs) || DEFAULT_RPC_TIMEOUT_MS, minRpcTimeoutMs, maxRpcTimeoutMs);

      const cleanupAbort = () => {
        if (res && onResClose) {
          res.off('close', onResClose);
        }
      };

      const onResClose = () => {
        if (res && !res.writableEnded) {
          const pending = session.pendingRpcs.get(reqId);
          if (pending) {
            clearTimeout(pending.timer);
            session.pendingRpcs.delete(reqId);
            cleanupAbort();
            const err = new Error('client_aborted');
            err.status = 499;
            err.errorCode = 'client_aborted';
            reject(err);
          }
        }
      };

      const timer = setTimeout(() => {
        session.pendingRpcs.delete(reqId);
        cleanupAbort();
        const err = new Error('rpc_timeout');
        err.status = 504;
        err.errorCode = 'rpc_timeout';
        reject(err);
      }, effectiveTimeout);

      session.pendingRpcs.set(reqId, {
        method,
        createdAt: Date.now(),
        timer,
        resolve: (val) => {
          cleanupAbort();
          resolve(val);
        },
        reject: (err) => {
          cleanupAbort();
          reject(err);
        },
      });

      if (res) {
        res.on('close', onResClose);
      }

      const sent = pushToDevice(session, {
        type: 'rpc_request',
        reqId,
        method,
        params: params && typeof params === 'object' ? params : {},
      });

      if (!sent) {
        clearTimeout(timer);
        session.pendingRpcs.delete(reqId);
        cleanupAbort();
        destroySession(session, 'device_disconnected');
        const err = new Error('device_disconnected');
        err.status = 410;
        err.errorCode = 'device_disconnected';
        reject(err);
      }
    });
  }

  function handleWsMessage(ws, rawData, isBinary) {
    if (isBinary) {
      sendWsJson(ws, { type: 'error', error: 'binary_not_supported' });
      return;
    }

    let msg;
    try {
      const text = typeof rawData === 'string' ? rawData : rawData.toString('utf8');
      msg = JSON.parse(text);
    } catch {
      sendWsJson(ws, { type: 'error', error: 'invalid_json' });
      return;
    }

    if (!msg || typeof msg !== 'object' || typeof msg.type !== 'string') {
      sendWsJson(ws, { type: 'error', error: 'invalid_message' });
      return;
    }

    const now = Date.now();
    const existing = wsToSession.get(ws);

    switch (msg.type) {
      case 'register_pair': {
        if (existing && existing.state === 'paired') {
          sendWsJson(ws, { type: 'error', error: 'already_paired' });
          return;
        }
        const pairCode = normalizePairCode(msg.pairCode);
        if (!isValidPairCode(pairCode)) {
          sendWsJson(ws, { type: 'error', error: 'invalid_pair_code' });
          return;
        }
        const conflict = waitingByPairCode.get(pairCode);
        if (conflict && conflict !== existing) {
          sendWsJson(ws, { type: 'error', error: 'pair_code_conflict' });
          return;
        }
        if (existing && existing.state === 'waiting') {
          destroySession(existing, 're_registered');
        }
        // Clear any stale claimed entry if a device freshly registers a new session
        claimedCodes.delete(pairCode);

        const clientIp = ws.clientIp || 'unknown';
        if (maxSessions > 0 && sessionsById.size >= maxSessions) {
          sendWsJson(ws, { type: 'error', error: 'capacity_full' });
          return;
        }
        if (maxSessionsPerIp > 0 && countSessionsForIp(clientIp) >= maxSessionsPerIp) {
          sendWsJson(ws, { type: 'error', error: 'ip_capacity_full' });
          return;
        }

        const ttlSec = clamp(
          msg.ttlSec !== undefined ? Number(msg.ttlSec) : 1800,
          minSessionTtlSec,
          maxSessionTtlSec
        );
        const expiresAt = now + ttlSec * 1000;
        const deviceMeta = (msg.deviceMeta && typeof msg.deviceMeta === 'object' && !Array.isArray(msg.deviceMeta))
          ? msg.deviceMeta
          : {};

        const session = {
          sessionId: generateSessionId(),
          transport: 'ws',
          ws,
          deviceToken: null,
          eventQueue: null,
          pollWaiter: null,
          lastSeenAt: now,
          state: 'waiting',
          pairCode,
          sessionToken: null,
          deviceMeta,
          clientName: null,
          peerAddr: null,
          clientIp,
          createdAt: now,
          expiresAt,
          failedAttempts: 0,
          destroyed: false,
          pendingRpcs: new Map(),
        };

        sessionsById.set(session.sessionId, session);
        waitingByPairCode.set(pairCode, session);
        wsToSession.set(ws, session);

        logger('info', 'session_waiting', { sessionId: session.sessionId, ttlSec });
        sendWsJson(ws, {
          type: 'waiting_pair',
          sessionId: session.sessionId,
          expiresAt: session.expiresAt,
        });
        return;
      }

      case 'refresh_pair': {
        if (!existing || existing.destroyed) {
          sendWsJson(ws, { type: 'error', error: 'no_session' });
          return;
        }
        if (existing.state !== 'waiting') {
          sendWsJson(ws, { type: 'error', error: 'already_paired' });
          return;
        }
        const newCode = normalizePairCode(msg.pairCode);
        if (!isValidPairCode(newCode)) {
          sendWsJson(ws, { type: 'error', error: 'invalid_pair_code' });
          return;
        }
        const conflict = waitingByPairCode.get(newCode);
        if (conflict && conflict !== existing) {
          sendWsJson(ws, { type: 'error', error: 'pair_code_conflict' });
          return;
        }

        if (existing.pairCode && waitingByPairCode.get(existing.pairCode) === existing) {
          waitingByPairCode.delete(existing.pairCode);
        }
        claimedCodes.delete(newCode);
        existing.pairCode = newCode;
        existing.failedAttempts = 0;
        waitingByPairCode.set(newCode, existing);

        if (msg.ttlSec !== undefined) {
          const ttlSec = clamp(Number(msg.ttlSec), minSessionTtlSec, maxSessionTtlSec);
          existing.expiresAt = now + ttlSec * 1000;
        }
        if (msg.deviceMeta && typeof msg.deviceMeta === 'object' && !Array.isArray(msg.deviceMeta)) {
          existing.deviceMeta = msg.deviceMeta;
        }

        logger('info', 'session_pair_refreshed', { sessionId: existing.sessionId });
        sendWsJson(ws, {
          type: 'waiting_pair',
          sessionId: existing.sessionId,
          expiresAt: existing.expiresAt,
        });
        return;
      }

      case 'extend_ttl': {
        if (!existing || existing.destroyed) {
          sendWsJson(ws, { type: 'error', error: 'no_session' });
          return;
        }
        const addSec = clamp(
          msg.ttlSec !== undefined ? Number(msg.ttlSec) : 1800,
          minSessionTtlSec,
          maxSessionTtlSec
        );
        const maxExpiresAt = now + maxSessionTtlSec * 1000;
        const base = Math.max(now, existing.expiresAt);
        existing.expiresAt = Math.min(maxExpiresAt, base + addSec * 1000);

        logger('info', 'session_ttl_extended', { sessionId: existing.sessionId, expiresAt: existing.expiresAt });
        sendWsJson(ws, {
          type: 'ttl_extended',
          sessionId: existing.sessionId,
          expiresAt: existing.expiresAt,
        });
        return;
      }

      case 'rpc_response': {
        if (!existing || existing.destroyed || typeof msg.reqId !== 'string') return;
        const pending = existing.pendingRpcs.get(msg.reqId);
        if (!pending) return;
        clearTimeout(pending.timer);
        existing.pendingRpcs.delete(msg.reqId);
        const payload = { ok: Boolean(msg.ok) };
        if (msg.result !== undefined) payload.result = msg.result;
        if (msg.error !== undefined) payload.error = msg.error;
        pending.resolve(payload);
        return;
      }

      case 'device_disconnect': {
        const reason = typeof msg.reason === 'string' && msg.reason.trim()
          ? msg.reason.trim().slice(0, 64)
          : 'device_disconnect';
        if (existing) {
          destroySession(existing, reason);
        }
        try {
          ws.close(1000, reason);
        } catch {
          // ignore
        }
        return;
      }

      case 'ping': {
        sendWsJson(ws, { type: 'pong', ts: now });
        return;
      }

      default: {
        sendWsJson(ws, { type: 'error', error: 'unknown_message_type' });
      }
    }
  }

  function authenticateSession(req, res, sessionId) {
    const token = extractBearerToken(req);
    if (!token) {
      sendJson(res, 401, { ok: false, error: 'missing_token' });
      return null;
    }

    const session = sessionsById.get(sessionId);
    if (!session || session.destroyed) {
      sendJson(res, 410, { ok: false, error: 'session_gone' });
      return null;
    }

    if (Date.now() >= session.expiresAt) {
      expireSession(session);
      sendJson(res, 410, { ok: false, error: 'session_expired' });
      return null;
    }

    if (!isDeviceConnected(session)) {
      destroySession(session, 'device_disconnected');
      sendJson(res, 410, { ok: false, error: 'device_disconnected' });
      return null;
    }

    if (session.state !== 'paired' || !session.sessionToken) {
      sendJson(res, 401, { ok: false, error: 'session_not_paired' });
      return null;
    }

    if (!safeEqual(token, session.sessionToken)) {
      sendJson(res, 401, { ok: false, error: 'invalid_token' });
      return null;
    }

    return session;
  }

  function authenticateDeviceSession(req, res, sessionId) {
    const token = extractBearerToken(req);
    if (!token) {
      sendJson(res, 401, { ok: false, error: 'missing_token' });
      return null;
    }
    if (typeof sessionId !== 'string' || !sessionId.trim()) {
      sendJson(res, 400, { ok: false, error: 'invalid_session_id' });
      return null;
    }
    const session = sessionsById.get(sessionId.trim());
    if (!session || session.destroyed || session.transport !== 'http') {
      sendJson(res, 410, { ok: false, error: 'session_gone' });
      return null;
    }
    if (Date.now() >= session.expiresAt) {
      expireSession(session);
      sendJson(res, 410, { ok: false, error: 'session_expired' });
      return null;
    }
    if (!session.deviceToken || !safeEqual(token, session.deviceToken)) {
      sendJson(res, 401, { ok: false, error: 'invalid_token' });
      return null;
    }
    session.lastSeenAt = Date.now();
    return session;
  }

  async function handleHttpRequest(req, res) {
    let urlObj;
    try {
      urlObj = new URL(req.url || '/', 'http://localhost');
    } catch {
      sendJson(res, 400, { ok: false, error: 'invalid_url' });
      return;
    }

    let pathname = urlObj.pathname;
    if (pathname.length > 1 && pathname.endsWith('/')) {
      pathname = pathname.slice(0, -1);
    }
    const method = (req.method || 'GET').toUpperCase();

    // 1. GET /health
    if (pathname === '/health') {
      if (method !== 'GET') {
        sendJson(res, 405, { ok: false, error: 'method_not_allowed' }, { Allow: 'GET' });
        return;
      }
      const stats = getStats();
      sendJson(res, 200, { ok: true, ...stats });
      return;
    }

    // 1.5. Pure HTTPS device long-polling endpoints (CDN / no-WSS compatible)
    if (pathname.startsWith('/api/device/')) {
      if (method !== 'POST') {
        sendJson(res, 405, { ok: false, error: 'method_not_allowed' }, { Allow: 'POST' });
        return;
      }

      // POST /api/device/register
      if (pathname === '/api/device/register') {
        if (!checkRelaySecret(req)) {
          sendJson(res, 401, { ok: false, error: 'unauthorized_relay_secret' });
          return;
        }
        let body;
        try {
          body = await readJsonBody(req, Math.min(maxPayloadBytes, 64 * 1024));
        } catch (err) {
          sendJson(res, err.status || 400, { ok: false, error: err.errorCode || 'invalid_json' });
          return;
        }

        const pairCode = normalizePairCode(body.pairCode);
        if (!isValidPairCode(pairCode)) {
          sendJson(res, 400, { ok: false, error: 'invalid_pair_code' });
          return;
        }
        const conflict = waitingByPairCode.get(pairCode);
        if (conflict) {
          sendJson(res, 409, { ok: false, error: 'pair_code_conflict' });
          return;
        }

        const clientIp = getClientIp(req);
        if (maxSessions > 0 && sessionsById.size >= maxSessions) {
          sendJson(res, 503, { ok: false, error: 'capacity_full' });
          return;
        }
        if (maxSessionsPerIp > 0 && countSessionsForIp(clientIp) >= maxSessionsPerIp) {
          sendJson(res, 503, { ok: false, error: 'ip_capacity_full' });
          return;
        }

        claimedCodes.delete(pairCode);
        const now = Date.now();
        const ttlSec = clamp(
          body.ttlSec !== undefined ? Number(body.ttlSec) : 1800,
          minSessionTtlSec,
          maxSessionTtlSec
        );
        const expiresAt = now + ttlSec * 1000;
        const deviceMeta = (body.deviceMeta && typeof body.deviceMeta === 'object' && !Array.isArray(body.deviceMeta))
          ? body.deviceMeta
          : {};
        const deviceToken = crypto.randomBytes(32).toString('hex');

        const session = {
          sessionId: generateSessionId(),
          transport: 'http',
          ws: null,
          deviceToken,
          eventQueue: [],
          pollWaiter: null,
          lastSeenAt: now,
          state: 'waiting',
          pairCode,
          sessionToken: null,
          deviceMeta,
          clientName: null,
          peerAddr: null,
          clientIp,
          createdAt: now,
          expiresAt,
          failedAttempts: 0,
          destroyed: false,
          pendingRpcs: new Map(),
        };

        sessionsById.set(session.sessionId, session);
        waitingByPairCode.set(pairCode, session);
        logger('info', 'session_waiting', { sessionId: session.sessionId, transport: 'http', ttlSec });
        sendJson(res, 200, {
          ok: true,
          sessionId: session.sessionId,
          deviceToken,
          expiresAt: session.expiresAt,
          pollWaitMs: DEFAULT_HTTP_POLL_WAIT_MS,
        });
        return;
      }

      // POST /api/device/poll
      if (pathname === '/api/device/poll') {
        let body;
        try {
          body = await readJsonBody(req, 16 * 1024);
        } catch (err) {
          sendJson(res, err.status || 400, { ok: false, error: err.errorCode || 'invalid_json' });
          return;
        }
        const session = authenticateDeviceSession(req, res, body.sessionId);
        if (!session) return;

        if (session.eventQueue.length > 0) {
          const events = session.eventQueue.splice(0);
          sendJson(res, 200, { ok: true, events, expiresAt: session.expiresAt });
          return;
        }

        const waitMs = clamp(
          body.waitMs !== undefined ? Number(body.waitMs) : DEFAULT_HTTP_POLL_WAIT_MS,
          0,
          MAX_HTTP_POLL_WAIT_MS
        );
        if (waitMs <= 0) {
          sendJson(res, 200, { ok: true, events: [], expiresAt: session.expiresAt });
          return;
        }

        if (session.pollWaiter) {
          settleHttpPollWaiter(session, {
            ok: true,
            superseded: true,
            events: [],
            expiresAt: session.expiresAt,
          });
        }

        const onClose = () => {
          if (session.pollWaiter && session.pollWaiter.res === res) {
            clearTimeout(session.pollWaiter.timer);
            session.pollWaiter = null;
          }
        };
        const timer = setTimeout(() => {
          if (session.pollWaiter && session.pollWaiter.res === res) {
            session.lastSeenAt = Date.now();
            settleHttpPollWaiter(session, {
              ok: true,
              events: [],
              expiresAt: session.expiresAt,
            });
          }
        }, waitMs);
        res.on('close', onClose);
        session.pollWaiter = {
          res,
          timer,
          cleanup: () => res.off('close', onClose),
        };
        return;
      }

      // POST /api/device/reply
      if (pathname === '/api/device/reply') {
        let body;
        try {
          body = await readJsonBody(req, maxPayloadBytes);
        } catch (err) {
          sendJson(res, err.status || 400, { ok: false, error: err.errorCode || 'invalid_json' });
          return;
        }
        const session = authenticateDeviceSession(req, res, body.sessionId);
        if (!session) return;

        if (typeof body.reqId !== 'string' || !body.reqId) {
          sendJson(res, 400, { ok: false, error: 'invalid_req_id' });
          return;
        }
        const pending = session.pendingRpcs.get(body.reqId);
        if (pending) {
          clearTimeout(pending.timer);
          session.pendingRpcs.delete(body.reqId);
          const payload = { ok: Boolean(body.ok) };
          if (body.result !== undefined) payload.result = body.result;
          if (body.error !== undefined) payload.error = body.error;
          pending.resolve(payload);
        }
        sendJson(res, 200, { ok: true });
        return;
      }

      // POST /api/device/refresh
      if (pathname === '/api/device/refresh') {
        let body;
        try {
          body = await readJsonBody(req, 64 * 1024);
        } catch (err) {
          sendJson(res, err.status || 400, { ok: false, error: err.errorCode || 'invalid_json' });
          return;
        }
        const session = authenticateDeviceSession(req, res, body.sessionId);
        if (!session) return;
        if (session.state !== 'waiting') {
          sendJson(res, 409, { ok: false, error: 'already_paired' });
          return;
        }
        const newCode = normalizePairCode(body.pairCode);
        if (!isValidPairCode(newCode)) {
          sendJson(res, 400, { ok: false, error: 'invalid_pair_code' });
          return;
        }
        const conflict = waitingByPairCode.get(newCode);
        if (conflict && conflict !== session) {
          sendJson(res, 409, { ok: false, error: 'pair_code_conflict' });
          return;
        }
        if (session.pairCode && waitingByPairCode.get(session.pairCode) === session) {
          waitingByPairCode.delete(session.pairCode);
        }
        claimedCodes.delete(newCode);
        session.pairCode = newCode;
        session.failedAttempts = 0;
        waitingByPairCode.set(newCode, session);
        if (body.ttlSec !== undefined) {
          const ttlSec = clamp(Number(body.ttlSec), minSessionTtlSec, maxSessionTtlSec);
          session.expiresAt = Date.now() + ttlSec * 1000;
        }
        if (body.deviceMeta && typeof body.deviceMeta === 'object' && !Array.isArray(body.deviceMeta)) {
          session.deviceMeta = body.deviceMeta;
        }
        logger('info', 'session_pair_refreshed', { sessionId: session.sessionId, transport: 'http' });
        sendJson(res, 200, { ok: true, sessionId: session.sessionId, expiresAt: session.expiresAt });
        return;
      }

      // POST /api/device/extend
      if (pathname === '/api/device/extend') {
        let body;
        try {
          body = await readJsonBody(req, 16 * 1024);
        } catch (err) {
          sendJson(res, err.status || 400, { ok: false, error: err.errorCode || 'invalid_json' });
          return;
        }
        const session = authenticateDeviceSession(req, res, body.sessionId);
        if (!session) return;
        const now = Date.now();
        const addSec = clamp(
          body.ttlSec !== undefined ? Number(body.ttlSec) : 1800,
          minSessionTtlSec,
          maxSessionTtlSec
        );
        const maxExpiresAt = now + maxSessionTtlSec * 1000;
        const base = Math.max(now, session.expiresAt);
        session.expiresAt = Math.min(maxExpiresAt, base + addSec * 1000);
        logger('info', 'session_ttl_extended', {
          sessionId: session.sessionId,
          transport: 'http',
          expiresAt: session.expiresAt,
        });
        sendJson(res, 200, { ok: true, sessionId: session.sessionId, expiresAt: session.expiresAt });
        return;
      }

      // POST /api/device/disconnect
      if (pathname === '/api/device/disconnect') {
        let body;
        try {
          body = await readJsonBody(req, 16 * 1024);
        } catch (err) {
          sendJson(res, err.status || 400, { ok: false, error: err.errorCode || 'invalid_json' });
          return;
        }
        const session = authenticateDeviceSession(req, res, body.sessionId);
        if (!session) return;
        const reason = typeof body.reason === 'string' && body.reason.trim()
          ? body.reason.trim().slice(0, 64)
          : 'device_disconnect';
        destroySession(session, reason);
        sendJson(res, 200, { ok: true });
        return;
      }

      sendJson(res, 404, { ok: false, error: 'not_found' });
      return;
    }

    // 2. POST /api/pair/claim
    if (pathname === '/api/pair/claim') {
      if (method !== 'POST') {
        sendJson(res, 405, { ok: false, error: 'method_not_allowed' }, { Allow: 'POST' });
        return;
      }

      if (!checkRelaySecret(req)) {
        sendJson(res, 401, { ok: false, error: 'unauthorized_relay_secret' });
        return;
      }

      const clientIp = getClientIp(req);
      const retryAfterSec = checkIpRateLimit(clientIp);
      if (retryAfterSec !== null) {
        sendJson(
          res,
          429,
          { ok: false, error: 'rate_limited', retryAfterSec },
          { 'Retry-After': String(retryAfterSec) }
        );
        return;
      }

      let body;
      try {
        body = await readJsonBody(req, Math.min(maxPayloadBytes, 64 * 1024));
      } catch (err) {
        sendJson(res, err.status || 400, { ok: false, error: err.errorCode || 'invalid_json' });
        return;
      }

      const pairCode = normalizePairCode(body.pairCode);
      if (!isValidPairCode(pairCode)) {
        sendJson(res, 400, { ok: false, error: 'invalid_pair_code' });
        return;
      }

      const now = Date.now();
      const claimed = claimedCodes.get(pairCode);
      if (claimed) {
        if (claimed.expiresAt > now) {
          sendJson(res, 410, { ok: false, error: 'already_claimed' });
          return;
        }
        claimedCodes.delete(pairCode);
      }

      const requestedSessionId = typeof body.sessionId === 'string' && body.sessionId.trim()
        ? body.sessionId.trim()
        : null;
      let targetSession = null;
      if (requestedSessionId) {
        targetSession = sessionsById.get(requestedSessionId) || null;
        if (targetSession && targetSession.state === 'paired') {
          sendJson(res, 410, { ok: false, error: 'already_claimed' });
          return;
        }
      }

      const session = waitingByPairCode.get(pairCode);
      const sessionExpired = session && now >= session.expiresAt;
      if (sessionExpired) {
        expireSession(session);
      }

      const sessionInvalid = !session
        || session.destroyed
        || sessionExpired
        || session.state !== 'waiting'
        || !isDeviceConnected(session)
        || (requestedSessionId && session.sessionId !== requestedSessionId);

      if (sessionInvalid) {
        const limitResult = recordFailedAttempt(clientIp, targetSession);
        if (limitResult.sessionLocked) {
          sendJson(res, 429, { ok: false, error: 'pair_locked' });
          return;
        }
        if (limitResult.ipLocked) {
          sendJson(
            res,
            429,
            { ok: false, error: 'rate_limited', retryAfterSec: limitResult.retryAfterSec },
            { 'Retry-After': String(limitResult.retryAfterSec) }
          );
          return;
        }
        sendJson(res, 404, { ok: false, error: 'pair_code_not_found' });
        return;
      }

      // Atomic consumption of pairCode (no await between check & delete)
      waitingByPairCode.delete(pairCode);
      claimedCodes.set(pairCode, {
        claimedAt: now,
        expiresAt: Math.max(session.expiresAt, now + claimedCodeTtlMs),
      });

      const sessionToken = crypto.randomBytes(32).toString('hex');
      const clientName = sanitizeClientName(body.clientName);

      session.pairCode = null;
      session.state = 'paired';
      session.sessionToken = sessionToken;
      session.clientName = clientName;
      session.peerAddr = clientIp;

      // Reset IP failure counter after legitimate successful pairing
      ipFailures.delete(clientIp);

      pushToDevice(session, {
        type: 'peer_paired',
        sessionId: session.sessionId,
        clientName: session.clientName,
        peerAddr: session.peerAddr,
        expiresAt: session.expiresAt,
      });

      logger('info', 'session_paired', {
        sessionId: session.sessionId,
        clientName: session.clientName,
        peerAddr: session.peerAddr,
      });

      sendJson(res, 200, {
        ok: true,
        sessionId: session.sessionId,
        sessionToken: session.sessionToken,
        expiresAt: session.expiresAt,
        deviceMeta: session.deviceMeta,
      });
      return;
    }

    // 3. /api/sessions/:sessionId/(rpc|screenshot|disconnect)
    const sessionMatch = /^\/api\/sessions\/([^/]+)\/(rpc|screenshot|disconnect)$/.exec(pathname);
    if (sessionMatch) {
      let sessionId;
      try {
        sessionId = decodeURIComponent(sessionMatch[1]);
      } catch {
        sendJson(res, 400, { ok: false, error: 'invalid_session_id' });
        return;
      }
      const action = sessionMatch[2];

      if (action === 'rpc') {
        if (method !== 'POST') {
          sendJson(res, 405, { ok: false, error: 'method_not_allowed' }, { Allow: 'POST' });
          return;
        }
        const session = authenticateSession(req, res, sessionId);
        if (!session) return;

        let body;
        try {
          body = await readJsonBody(req, maxPayloadBytes);
        } catch (err) {
          sendJson(res, err.status || 400, { ok: false, error: err.errorCode || 'invalid_json' });
          return;
        }

        if (typeof body.method !== 'string' || !body.method.trim()) {
          sendJson(res, 400, { ok: false, error: 'invalid_method' });
          return;
        }

        const rpcParams = (body.params && typeof body.params === 'object' && !Array.isArray(body.params))
          ? body.params
          : {};
        const timeoutMs = clamp(
          body.timeoutMs !== undefined ? Number(body.timeoutMs) : DEFAULT_RPC_TIMEOUT_MS,
          minRpcTimeoutMs,
          maxRpcTimeoutMs
        );

        try {
          const rpcResult = await dispatchRpc(session, body.method.trim(), rpcParams, timeoutMs, res);
          sendJson(
            res,
            200,
            { ...rpcResult, expiresAt: session.expiresAt },
            { 'X-Session-Expires-At': String(session.expiresAt) }
          );
        } catch (err) {
          const status = err.status || 500;
          sendJson(res, status, { ok: false, error: err.errorCode || 'rpc_failed' });
        }
        return;
      }

      if (action === 'screenshot') {
        if (method !== 'GET') {
          sendJson(res, 405, { ok: false, error: 'method_not_allowed' }, { Allow: 'GET' });
          return;
        }
        const session = authenticateSession(req, res, sessionId);
        if (!session) return;

        const params = {};
        let timeoutMs = DEFAULT_RPC_TIMEOUT_MS;
        for (const [key, val] of urlObj.searchParams.entries()) {
          if (key === 'timeoutMs' || key === 'timeout_ms') {
            const parsed = Number(val);
            if (Number.isFinite(parsed)) timeoutMs = parsed;
            continue;
          }
          if (key === 'scale') {
            const parsed = Number(val);
            if (Number.isFinite(parsed)) params.scale = parsed;
            continue;
          }
          if (key === 'quality') {
            const parsed = Number.parseInt(val, 10);
            if (Number.isFinite(parsed)) params.quality = parsed;
            continue;
          }
          if (key === 'displayId' || key === 'display_id') {
            const parsed = Number.parseInt(val, 10);
            if (Number.isFinite(parsed)) params.displayId = parsed;
            continue;
          }
          params[key] = val;
        }

        let rpcResult;
        try {
          rpcResult = await dispatchRpc(session, 'screen.capture', params, timeoutMs, res);
        } catch (err) {
          const status = err.status || 500;
          sendJson(res, status, { ok: false, error: err.errorCode || 'screenshot_failed' });
          return;
        }

        if (!rpcResult.ok || !rpcResult.result || typeof rpcResult.result !== 'object') {
          sendJson(res, 502, { ok: false, error: rpcResult.error || 'screenshot_failed' });
          return;
        }

        const r = rpcResult.result;
        const b64 = typeof r.dataBase64 === 'string'
          ? r.dataBase64
          : (typeof r.data === 'string' ? r.data : (typeof r.base64 === 'string' ? r.base64 : ''));
        if (!b64) {
          sendJson(res, 502, { ok: false, error: 'empty_screenshot_data' });
          return;
        }

        const imgBuf = Buffer.from(b64, 'base64');
        let mime = 'image/jpeg';
        if (typeof r.mime === 'string' && r.mime.startsWith('image/')) {
          mime = r.mime;
        } else if (typeof r.format === 'string' && r.format.toLowerCase() === 'png') {
          mime = 'image/png';
        }

        if (res.writableEnded || res.destroyed) return;
        const headers = {
          'Content-Type': mime,
          'Content-Length': String(imgBuf.length),
          'Cache-Control': 'no-store',
          'X-Content-Type-Options': 'nosniff',
          'X-Session-Expires-At': String(session.expiresAt),
        };
        if (Number.isFinite(r.width)) headers['X-Image-Width'] = String(r.width);
        if (Number.isFinite(r.height)) headers['X-Image-Height'] = String(r.height);
        if (typeof r.capturePath === 'string') headers['X-Capture-Path'] = r.capturePath;

        res.writeHead(200, headers);
        res.end(imgBuf);
        return;
      }

      if (action === 'disconnect') {
        if (method !== 'POST') {
          sendJson(res, 405, { ok: false, error: 'method_not_allowed' }, { Allow: 'POST' });
          return;
        }
        const session = authenticateSession(req, res, sessionId);
        if (!session) return;

        // Drain optional body cleanly without failing on empty body
        try {
          await readJsonBody(req, 16 * 1024);
        } catch {
          // ignore body errors on disconnect
        }

        pushToDevice(session, {
          type: 'peer_disconnected',
          reason: 'client_disconnect',
        });
        destroySession(session, 'client_disconnect');
        sendJson(res, 200, { ok: true });
        return;
      }
    }

    sendJson(res, 404, { ok: false, error: 'not_found' });
  }

  const httpServer = http.createServer((req, res) => {
    Promise.resolve(handleHttpRequest(req, res)).catch((err) => {
      logger('error', 'http_handler_error', { message: err?.message || String(err) });
      sendJson(res, 500, { ok: false, error: 'internal_error' });
    });
  });

  const wss = new WebSocketServer({
    noServer: true,
    maxPayload: maxPayloadBytes,
  });

  wss.on('connection', (ws) => {
    ws.isAlive = true;
    if (!ws.clientIp) ws.clientIp = 'unknown';

    ws.on('pong', () => {
      ws.isAlive = true;
    });

    ws.on('message', (data, isBinary) => {
      handleWsMessage(ws, data, isBinary);
    });

    ws.on('close', () => {
      const session = wsToSession.get(ws);
      if (session) {
        destroySession(session, 'device_disconnected');
      }
    });

    ws.on('error', (err) => {
      logger('warn', 'ws_client_error', { message: err?.message || String(err) });
      const session = wsToSession.get(ws);
      if (session) {
        destroySession(session, 'device_ws_error');
      }
    });
  });

  httpServer.on('upgrade', (req, socket, head) => {
    let pathname = '/';
    try {
      const urlObj = new URL(req.url || '/', 'http://localhost');
      pathname = urlObj.pathname;
      if (pathname.length > 1 && pathname.endsWith('/')) {
        pathname = pathname.slice(0, -1);
      }
    } catch {
      socket.write('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }

    if (pathname !== '/ws/device') {
      socket.write('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }

    if (!checkRelaySecret(req)) {
      rejectUpgrade(socket, 401, 'Unauthorized', 'unauthorized_relay_secret');
      return;
    }

    const clientIp = getClientIp(req);
    // 约束未 register 的空闲 WS，避免占坑不配对（默认与 MAX_SESSIONS 对齐）
    if (maxWsTotal > 0 && wss.clients.size >= maxWsTotal) {
      rejectUpgrade(socket, 503, 'Service Unavailable', 'capacity_full');
      return;
    }
    if (maxWsPerIp > 0 && countWsForIp(clientIp) >= maxWsPerIp) {
      rejectUpgrade(socket, 503, 'Service Unavailable', 'ip_capacity_full');
      return;
    }

    wss.handleUpgrade(req, socket, head, (ws) => {
      ws.clientIp = clientIp;
      wss.emit('connection', ws, req);
    });
  });

  // Periodic WS ping/pong liveness check (default 25s)
  const pingTimer = setInterval(() => {
    for (const ws of wss.clients) {
      if (ws.isAlive === false) {
        const session = wsToSession.get(ws);
        if (session) {
          destroySession(session, 'device_heartbeat_timeout');
        }
        ws.terminate();
        continue;
      }
      ws.isAlive = false;
      try {
        ws.ping();
      } catch {
        ws.terminate();
      }
    }
  }, wsPingIntervalMs);
  pingTimer.unref();

  // Periodic expired session & cache sweep (default 5s)
  const cleanupTimer = setInterval(() => {
    const now = Date.now();
    for (const session of Array.from(sessionsById.values())) {
      if (now >= session.expiresAt) {
        expireSession(session);
      } else if (session.transport === 'http' && !session.pollWaiter && (now - session.lastSeenAt) >= httpDeviceTimeoutMs) {
        destroySession(session, 'device_heartbeat_timeout');
      }
    }
    for (const [code, entry] of claimedCodes.entries()) {
      if (now >= entry.expiresAt) {
        claimedCodes.delete(code);
      }
    }
    for (const [ip, entry] of ipFailures.entries()) {
      entry.timestamps = entry.timestamps.filter((t) => now - t < rateLimitWindowMs);
      if (entry.timestamps.length === 0 && entry.lockedUntil <= now) {
        ipFailures.delete(ip);
      }
    }
  }, cleanupIntervalMs);
  cleanupTimer.unref();

  let listenPromise = null;
  let closed = false;

  function listen(overridePort = port, overrideHost = host) {
    if (listenPromise) return listenPromise;
    listenPromise = new Promise((resolve, reject) => {
      const onError = (err) => {
        listenPromise = null;
        reject(err);
      };
      httpServer.once('error', onError);
      httpServer.listen(overridePort, overrideHost, () => {
        httpServer.off('error', onError);
        const addr = httpServer.address();
        const actualPort = typeof addr === 'object' && addr ? addr.port : overridePort;
        const actualHost = typeof addr === 'object' && addr ? addr.address : overrideHost;
        const connectHost = actualHost === '0.0.0.0' || actualHost === '::' ? '127.0.0.1' : actualHost;
        logger('info', 'relay_listening', {
          host: actualHost,
          port: actualPort,
          secretProtected: Boolean(accessSecret),
          maxSessions,
          maxSessionsPerIp,
          maxWsPerIp,
          maxWsTotal,
        });
        resolve({
          host: actualHost,
          port: actualPort,
          url: `http://${connectHost}:${actualPort}`,
          wsUrl: `ws://${connectHost}:${actualPort}/ws/device`,
        });
      });
    });
    return listenPromise;
  }

  function close() {
    if (closed) return Promise.resolve();
    closed = true;
    clearInterval(pingTimer);
    clearInterval(cleanupTimer);

    for (const session of Array.from(sessionsById.values())) {
      destroySession(session, 'server_shutdown');
    }
    for (const ws of wss.clients) {
      try {
        ws.terminate();
      } catch {
        // ignore
      }
    }

    return new Promise((resolve) => {
      wss.close(() => {
        if (!httpServer.listening) {
          resolve();
          return;
        }
        httpServer.close(() => resolve());
      });
    });
  }

  return {
    httpServer,
    wss,
    listen,
    close,
    getStats,
  };
}

function loadDotEnvIfPresent(envFilePath) {
  if (!fs.existsSync(envFilePath)) return;
  try {
    const content = fs.readFileSync(envFilePath, 'utf8');
    for (const rawLine of content.split(/\r?\n/)) {
      const line = rawLine.trim();
      if (!line || line.startsWith('#')) continue;
      const eqIdx = line.indexOf('=');
      if (eqIdx <= 0) continue;
      const key = line.slice(0, eqIdx).trim();
      if (!key || Object.prototype.hasOwnProperty.call(process.env, key)) continue;
      let val = line.slice(eqIdx + 1).trim();
      if ((val.startsWith('"') && val.endsWith('"')) || (val.startsWith("'") && val.endsWith("'"))) {
        val = val.slice(1, -1);
      }
      process.env[key] = val;
    }
  } catch {
    // ignore unreadable .env
  }
}

const currentFile = fileURLToPath(import.meta.url);
const isMain = Boolean(process.argv[1]) && path.resolve(process.argv[1]) === path.resolve(currentFile);

if (isMain) {
  loadDotEnvIfPresent(path.join(path.dirname(currentFile), '.env'));
  const relay = createRelayServer();
  relay.listen().catch((err) => {
    console.error('[relay] failed to start:', err);
    process.exit(1);
  });

  const shutdown = (signal) => {
    console.log(`[relay] received ${signal}, shutting down...`);
    relay.close().finally(() => process.exit(0));
  };
  process.on('SIGINT', () => shutdown('SIGINT'));
  process.on('SIGTERM', () => shutdown('SIGTERM'));
}
