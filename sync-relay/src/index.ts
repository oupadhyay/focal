/**
 * Focal Sync Relay — Zero-Knowledge Stateless E2EE Cloudflare Worker + Durable Object.
 *
 * Security & Privacy Invariants:
 * - Routes `/v1/rooms/:roomId` strictly for 64-character lowercase hex `roomId`s
 *   (derived client-side via HKDF; never linked to identity, email, or account).
 * - Never inspects, parses, or logs decrypted plaintext. Every payload is treated
 *   as an opaque ciphertext wire frame (`<= 64 KB`).
 * - Uses Cloudflare Durable Objects WebSocket Hibernation API (`acceptWebSocket`,
 *   `webSocketMessage`, `webSocketClose`, `alarm`) for zero idle memory billing.
 * - Buffers at most the last 100 opaque ciphertext frames with strict 7-day TTL
 *   alarm eviction (`storage.deleteAll()`) for offline device catch-up.
 * - Optionally forwards opaque ciphertext wakeups to Firebase Cloud Messaging (FCM)
 *   without ever inspecting plaintext.
 */

export const MAX_FRAME_BYTES = 64 * 1024; // 64 KB
export const MIN_WIRE_FRAME_DECODED_BYTES = 28; // 12-byte IV + 16-byte AES-256-GCM tag
export const MAX_FCM_INLINE_WIRE_FRAME_BYTES = 3072; // <= 3 KB inline in FCM data; > 3 KB sends wakeOnly
export const MAX_ROOM_CONNECTIONS = 16;
export const RING_BUFFER_CAPACITY = 100;
export const RING_BUFFER_TTL_MS = 7 * 24 * 60 * 60 * 1000; // 7 days
export const RATE_LIMIT_WINDOW_MS = 60_000; // 1 minute sliding window
export const MAX_WS_FRAMES_PER_MINUTE = 120;
export const MAX_WAKEUP_REQUESTS_PER_MINUTE = 30;
export const MAX_FCM_TOKEN_LENGTH = 4096;
export const MAX_DEVICE_TAG_LENGTH = 128;
export const V2_AUTH_CLOCK_SKEW_SEC = 120; // +/- 2 minute replay window
export const V2_AUTH_NONCE_CACHE_CAP = 512;
export const V2_WS_SUBPROTOCOL = "focal-sync-v2";
export const V2_ROOM_ID_DOMAIN_PREFIX = "focal-room-v2:";

const STORAGE_KEY_RING_BUFFER = "ringBuffer";
const STORAGE_KEY_PUSH_TARGETS = "pushTargets";
const STORAGE_KEY_ROOM_ID = "roomId";
const STORAGE_KEY_ROOM_AUTH_KEY = "roomAuthKeyV2";
const STORAGE_KEY_AUTH_NONCES = "v2AuthNonces";

export interface Env {
  FOCAL_ROOMS: DurableObjectNamespace;
  FCM_ENDPOINT?: string;
  FCM_BEARER_TOKEN?: string;
}

export interface BufferedCiphertextFrame {
  frame: string;
  storedAtMs: number;
}

export interface StoredPushTarget {
  fcmToken: string;
  deviceTag: string;
  updatedAtMs: number;
}

interface SocketAttachment {
  roomId: string;
  deviceTag: string | null;
}

interface WakeupRequestBody {
  wireFrame?: unknown;
  fcmToken?: unknown;
  deviceTag?: unknown;
}

const ROOM_ROUTE_REGEX = /^\/(v1|v2)\/rooms\/([^/]+)(\/wakeup)?$/;
const ROOM_ID_HEX_REGEX = /^[0-9a-f]{64}$/;
const WIRE_FRAME_BASE64URL_REGEX = /^[A-Za-z0-9_-]+$/;
const FCM_TOKEN_ASCII_REGEX = /^[\x21-\x7E]+$/;
const DEVICE_TAG_ASCII_REGEX = /^[\x20-\x7E]+$/;

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder("utf-8", {
  fatal: true,
  ignoreBOM: false,
});

/**
 * Validates that `roomId` is an exact 64-character lowercase hex string.
 */
export function isValidRoomId(roomId: string): boolean {
  return typeof roomId === "string" && ROOM_ID_HEX_REGEX.test(roomId);
}

/**
 * Validates that an opaque ciphertext `wireFrame` is unpadded RFC 4648 §5 base64url
 * (`^[A-Za-z0-9_-]+$`, `len % 4 !== 1`), fits within `MAX_FRAME_BYTES`, and decodes
 * to at least `28` bytes (`12-byte IV + 16-byte AES-GCM auth tag`).
 */
export function isValidWireFrame(wireFrame: string): boolean {
  if (typeof wireFrame !== "string") {
    return false;
  }
  const len = wireFrame.length;
  if (len === 0 || len > MAX_FRAME_BYTES || len % 4 === 1) {
    return false;
  }
  if (!WIRE_FRAME_BASE64URL_REGEX.test(wireFrame)) {
    return false;
  }
  const decodedBytes = Math.floor((len * 3) / 4);
  return decodedBytes >= MIN_WIRE_FRAME_DECODED_BYTES;
}

export function isValidFcmToken(token: string): boolean {
  return (
    typeof token === "string" &&
    token.length >= 1 &&
    token.length <= MAX_FCM_TOKEN_LENGTH &&
    FCM_TOKEN_ASCII_REGEX.test(token)
  );
}

export function isValidDeviceTag(tag: string): boolean {
  return (
    typeof tag === "string" &&
    tag.length >= 1 &&
    tag.length <= MAX_DEVICE_TAG_LENGTH &&
    DEVICE_TAG_ASCII_REGEX.test(tag)
  );
}

function bytesToHex(bytes: Uint8Array): string {
  let out = "";
  for (let i = 0; i < bytes.byteLength; i++) {
    out += bytes[i]!.toString(16).padStart(2, "0");
  }
  return out;
}

function decodeBase64UrlNoPad(encoded: string): Uint8Array<ArrayBuffer> | null {
  if (
    typeof encoded !== "string" ||
    encoded.length === 0 ||
    encoded.length % 4 === 1 ||
    !WIRE_FRAME_BASE64URL_REGEX.test(encoded)
  ) {
    return null;
  }
  const padded =
    encoded.replace(/-/g, "+").replace(/_/g, "/") +
    "=".repeat((4 - (encoded.length % 4)) % 4);
  try {
    const bin = atob(padded);
    const out = new Uint8Array(new ArrayBuffer(bin.length));
    for (let i = 0; i < bin.length; i++) {
      out[i] = bin.charCodeAt(i);
    }
    return out;
  } catch {
    return null;
  }
}

function constantTimeEquals(a: Uint8Array, b: Uint8Array): boolean {
  if (a.byteLength !== b.byteLength) {
    return false;
  }
  let diff = 0;
  for (let i = 0; i < a.byteLength; i++) {
    diff |= a[i]! ^ b[i]!;
  }
  return diff === 0;
}

/**
 * Self-certifying v2 room ID commitment: `hex(SHA-256("focal-room-v2:" || roomAuthKey))`.
 */
export async function deriveV2RoomIdFromAuthKey(
  roomAuthKey: Uint8Array
): Promise<string> {
  const prefixBytes = textEncoder.encode(V2_ROOM_ID_DOMAIN_PREFIX);
  const input = new Uint8Array(
    new ArrayBuffer(prefixBytes.byteLength + roomAuthKey.byteLength)
  );
  input.set(prefixBytes, 0);
  input.set(roomAuthKey, prefixBytes.byteLength);
  const digest = await crypto.subtle.digest("SHA-256", input);
  return bytesToHex(new Uint8Array(digest));
}

export async function sha256Hex(bytes: ArrayBuffer | Uint8Array): Promise<string> {
  const buffer =
    bytes instanceof Uint8Array
      ? bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength)
      : bytes;
  const digest = await crypto.subtle.digest("SHA-256", buffer as ArrayBuffer);
  return bytesToHex(new Uint8Array(digest));
}

export function buildV2AuthCanonicalMessage(
  kind: "WS" | "WAKEUP",
  roomId: string,
  timestampSec: number,
  nonce: string,
  bodySha256Hex?: string
): string {
  if (kind === "WAKEUP") {
    return `focal-relay-v2\nWAKEUP\n${roomId}\n${timestampSec}\n${nonce}\n${bodySha256Hex ?? ""}`;
  }
  return `focal-relay-v2\nWS\n${roomId}\n${timestampSec}\n${nonce}`;
}

async function computeV2HmacBytes(
  roomAuthKey: Uint8Array<ArrayBuffer>,
  canonicalMessage: string
): Promise<Uint8Array> {
  const key = await crypto.subtle.importKey(
    "raw",
    roomAuthKey,
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = await crypto.subtle.sign(
    "HMAC",
    key,
    textEncoder.encode(canonicalMessage)
  );
  return new Uint8Array(sig);
}

interface ParsedV2AuthCredentials {
  timestampSec: number;
  nonce: string;
  macBytes: Uint8Array;
  providedKeyBytes: Uint8Array<ArrayBuffer> | null;
  hasV2Subprotocol: boolean;
}

function parseV2AuthFromRequest(
  request: Request,
  isWebSocket: boolean
): ParsedV2AuthCredentials | null {
  let rawAuthToken = request.headers.get("X-Focal-Auth")?.trim() ?? null;
  let rawKeyToken = request.headers.get("X-Focal-Room-Key")?.trim() ?? null;
  let hasV2Subprotocol = false;

  if (isWebSocket) {
    const protoHeader = request.headers.get("Sec-WebSocket-Protocol");
    if (protoHeader) {
      const tokens = protoHeader
        .split(",")
        .map((t) => t.trim())
        .filter((t) => t.length > 0);
      for (const token of tokens) {
        if (token === V2_WS_SUBPROTOCOL) {
          hasV2Subprotocol = true;
        } else if (token.startsWith("focal-auth.") && rawAuthToken === null) {
          rawAuthToken = token.slice("focal-auth.".length);
        } else if (token.startsWith("focal-key.") && rawKeyToken === null) {
          rawKeyToken = token.slice("focal-key.".length);
        }
      }
    }
  }

  if (!rawAuthToken) {
    return null;
  }
  const parts = rawAuthToken.split(".");
  if (parts.length !== 3) {
    return null;
  }
  const [tsRaw, nonce, macRaw] = parts;
  if (!tsRaw || !nonce || !macRaw || !/^\d{1,12}$/.test(tsRaw)) {
    return null;
  }
  const timestampSec = Number.parseInt(tsRaw, 10);
  if (!Number.isSafeInteger(timestampSec) || timestampSec <= 0) {
    return null;
  }
  if (nonce.length < 8 || nonce.length > 64 || !WIRE_FRAME_BASE64URL_REGEX.test(nonce)) {
    return null;
  }
  const macBytes = decodeBase64UrlNoPad(macRaw);
  if (!macBytes || macBytes.byteLength !== 32) {
    return null;
  }

  let providedKeyBytes: Uint8Array<ArrayBuffer> | null = null;
  if (rawKeyToken !== null) {
    const decodedKey = decodeBase64UrlNoPad(rawKeyToken);
    if (!decodedKey || decodedKey.byteLength !== 32) {
      return null;
    }
    providedKeyBytes = decodedKey;
  }

  return {
    timestampSec,
    nonce,
    macBytes,
    providedKeyBytes,
    hasV2Subprotocol,
  };
}

function jsonResponse(body: Record<string, unknown>, status: number): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
    },
  });
}

function createSwitchingProtocolsResponse(
  clientSocket: WebSocket,
  selectedSubprotocol?: string
): Response {
  const headers = selectedSubprotocol
    ? { "Sec-WebSocket-Protocol": selectedSubprotocol }
    : undefined;
  try {
    return new Response(null, {
      status: 101,
      headers,
      webSocket: clientSocket,
    });
  } catch {
    // Non-workerd runtimes (e.g. Node.js undici in unit tests) reject status 101 in Response constructor
    const fallback = new Response(null, { status: 200, headers });
    Object.defineProperty(fallback, "status", { value: 101 });
    Object.defineProperty(fallback, "webSocket", { value: clientSocket });
    return fallback;
  }
}

/**
 * Hibernatable Durable Object backing a single opaque `roomId`.
 */
export class FocalRoomDO implements DurableObject {
  private readonly state: DurableObjectState;
  private readonly env: Env;
  private readonly nowFn: () => number;
  private readonly fetchFn: typeof fetch;
  private readonly wsFrameTimestamps: number[] = [];
  private readonly wakeupTimestamps: number[] = [];
  private readonly seenAuthNonces = new Map<string, number>();
  private authNoncesLoaded = false;

  constructor(
    state: DurableObjectState,
    env: Env,
    options?: { nowFn?: () => number; fetchFn?: typeof fetch }
  ) {
    this.state = state;
    this.env = env;
    this.nowFn = options?.nowFn ?? (() => Date.now());
    this.fetchFn = options?.fetchFn ?? globalThis.fetch.bind(globalThis);
  }

  async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);
    const match = ROOM_ROUTE_REGEX.exec(url.pathname);
    if (!match) {
      return jsonResponse({ error: "Not found" }, 404);
    }

    const version = match[1] as "v1" | "v2";
    const roomId = match[2]!;
    const subRoute = match[3];

    if (!isValidRoomId(roomId)) {
      return jsonResponse(
        { error: "Invalid roomId: expected 64-character lowercase hex" },
        400
      );
    }

    if (subRoute === "/wakeup") {
      if (request.method !== "POST") {
        return jsonResponse({ error: "Method not allowed" }, 405);
      }
      return this.handleHttpWakeup(request, roomId, version);
    }

    if (request.method !== "GET") {
      return jsonResponse({ error: "Method not allowed" }, 405);
    }

    const upgradeHeader = request.headers.get("Upgrade");
    if (!upgradeHeader || upgradeHeader.toLowerCase() !== "websocket") {
      return jsonResponse({ error: "Expected Upgrade: websocket" }, 426);
    }

    let selectedSubprotocol: string | undefined = undefined;
    if (version === "v2") {
      const authResult = await this.verifyV2RequestAuth(
        request,
        roomId,
        "WS",
        undefined
      );
      if (!authResult.ok) {
        return authResult.response;
      }
      if (authResult.hasV2Subprotocol) {
        selectedSubprotocol = V2_WS_SUBPROTOCOL;
      }
    }

    const activeSockets = this.state.getWebSockets();
    if (activeSockets.length >= MAX_ROOM_CONNECTIONS) {
      return jsonResponse(
        {
          error: `Room connection cap (${MAX_ROOM_CONNECTIONS} devices) exceeded`,
        },
        429
      );
    }

    const rawDeviceTagHeader = request.headers.get("X-Focal-Device-Tag");
    let deviceTagHeader: string | null = null;
    if (rawDeviceTagHeader !== null) {
      const trimmed = rawDeviceTagHeader.trim();
      if (!isValidDeviceTag(trimmed)) {
        return jsonResponse(
          { error: `Invalid X-Focal-Device-Tag (expected 1..${MAX_DEVICE_TAG_LENGTH} printable ASCII chars)` },
          400
        );
      }
      deviceTagHeader = trimmed;
    }

    const rawFcmTokenHeader = request.headers.get("X-Focal-Fcm-Token");
    let fcmTokenHeader: string | null = null;
    if (rawFcmTokenHeader !== null) {
      const trimmed = rawFcmTokenHeader.trim();
      if (!isValidFcmToken(trimmed)) {
        return jsonResponse(
          { error: `Invalid X-Focal-Fcm-Token (expected 1..${MAX_FCM_TOKEN_LENGTH} printable ASCII chars)` },
          400
        );
      }
      fcmTokenHeader = trimmed;
    }

    await this.state.storage.put(STORAGE_KEY_ROOM_ID, roomId);
    if (fcmTokenHeader && deviceTagHeader) {
      await this.upsertPushTarget(fcmTokenHeader, deviceTagHeader);
    }

    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];

    const tags = deviceTagHeader ? [deviceTagHeader] : undefined;
    this.state.acceptWebSocket(server, tags);

    const attachment: SocketAttachment = {
      roomId,
      deviceTag: deviceTagHeader,
    };
    if (typeof server.serializeAttachment === "function") {
      server.serializeAttachment(attachment);
    }

    // Replay unexpired opaque ciphertext frames from the 100-item ring buffer
    const catchUpFrames = await this.loadActiveRingBuffer();
    for (const entry of catchUpFrames) {
      try {
        server.send(entry.frame);
      } catch {
        break;
      }
    }

    return createSwitchingProtocolsResponse(client, selectedSubprotocol);
  }

  async webSocketMessage(
    ws: WebSocket,
    message: string | ArrayBuffer
  ): Promise<void> {
    let wireFrame: string;
    let byteLength: number;

    if (typeof message === "string") {
      byteLength = textEncoder.encode(message).byteLength;
      if (byteLength === 0 || byteLength > MAX_FRAME_BYTES) {
        this.rejectOversizedOrEmptyFrame(ws, byteLength);
        return;
      }
      wireFrame = message;
    } else if (message instanceof ArrayBuffer) {
      byteLength = message.byteLength;
      if (byteLength === 0 || byteLength > MAX_FRAME_BYTES) {
        this.rejectOversizedOrEmptyFrame(ws, byteLength);
        return;
      }
      try {
        wireFrame = textDecoder.decode(message);
      } catch {
        this.safeClose(ws, 1007, "Invalid UTF-8 wire frame");
        return;
      }
    } else {
      this.safeClose(ws, 1003, "Unsupported WebSocket frame type");
      return;
    }

    if (!isValidWireFrame(wireFrame)) {
      this.safeClose(ws, 1007, "Invalid wire frame format");
      return;
    }

    if (
      !this.consumeRateLimitToken(
        this.wsFrameTimestamps,
        MAX_WS_FRAMES_PER_MINUTE
      )
    ) {
      this.safeClose(ws, 1008, "Room frame rate limit exceeded");
      return;
    }

    const attachment = this.readAttachment(ws);
    const roomId =
      attachment?.roomId ??
      (await this.state.storage.get<string>(STORAGE_KEY_ROOM_ID)) ??
      "";

    await this.appendFrameToRingBuffer(wireFrame);
    this.broadcastExcludingSender(wireFrame, ws);

    if (roomId) {
      await this.forwardOpaqueFcmWakeups(
        roomId,
        wireFrame,
        attachment?.deviceTag ?? null
      );
    }
  }

  async webSocketClose(
    ws: WebSocket,
    code: number,
    reason: string,
    _wasClean: boolean
  ): Promise<void> {
    this.safeClose(ws, code || 1000, reason || "Closed");
  }

  async webSocketError(ws: WebSocket, _error: unknown): Promise<void> {
    this.safeClose(ws, 1011, "WebSocket transport error");
  }

  /**
   * 7-day TTL eviction handler invoked by Cloudflare Durable Object alarms.
   */
  async alarm(): Promise<void> {
    const now = this.nowFn();
    const cutoff = now - RING_BUFFER_TTL_MS;

    const [rawBuffer, rawTargets] = await Promise.all([
      this.state.storage.get<BufferedCiphertextFrame[]>(STORAGE_KEY_RING_BUFFER),
      this.state.storage.get<StoredPushTarget[]>(STORAGE_KEY_PUSH_TARGETS),
    ]);

    const activeBuffer = Array.isArray(rawBuffer)
      ? rawBuffer.filter((item) => item.storedAtMs > cutoff)
      : [];
    const activeTargets = Array.isArray(rawTargets)
      ? rawTargets.filter((target) => target.updatedAtMs > cutoff)
      : [];

    if (activeBuffer.length === 0 && activeTargets.length === 0) {
      await this.state.storage.deleteAll();
      return;
    }

    await Promise.all([
      this.state.storage.put(STORAGE_KEY_RING_BUFFER, activeBuffer),
      this.state.storage.put(STORAGE_KEY_PUSH_TARGETS, activeTargets),
    ]);

    const earliestRemaining = Math.min(
      ...activeBuffer.map((b) => b.storedAtMs),
      ...activeTargets.map((t) => t.updatedAtMs)
    );
    if (Number.isFinite(earliestRemaining)) {
      await this.state.storage.setAlarm(earliestRemaining + RING_BUFFER_TTL_MS);
    }
  }

  private consumeRateLimitToken(
    timestamps: number[],
    maxPerWindow: number
  ): boolean {
    const now = this.nowFn();
    const windowStart = now - RATE_LIMIT_WINDOW_MS;
    let dropCount = 0;
    while (dropCount < timestamps.length && timestamps[dropCount]! <= windowStart) {
      dropCount += 1;
    }
    if (dropCount > 0) {
      timestamps.splice(0, dropCount);
    }
    if (timestamps.length >= maxPerWindow) {
      return false;
    }
    timestamps.push(now);
    return true;
  }

  private async verifyV2RequestAuth(
    request: Request,
    roomId: string,
    kind: "WS" | "WAKEUP",
    bodySha256Hex: string | undefined
  ): Promise<
    | { ok: true; hasV2Subprotocol: boolean }
    | { ok: false; response: Response }
  > {
    const parsed = parseV2AuthFromRequest(request, kind === "WS");
    if (!parsed) {
      return {
        ok: false,
        response: jsonResponse(
          { error: "Missing or malformed v2 HMAC room authentication", code: "AUTH_REQUIRED" },
          401
        ),
      };
    }

    const nowSec = Math.floor(this.nowFn() / 1000);
    if (Math.abs(nowSec - parsed.timestampSec) > V2_AUTH_CLOCK_SKEW_SEC) {
      return {
        ok: false,
        response: jsonResponse(
          { error: "v2 HMAC timestamp outside allowed clock skew window", code: "AUTH_EXPIRED" },
          401
        ),
      };
    }

    // Resolve or self-certify the room's 32-byte HMAC auth key
    const storedKeyRaw = await this.state.storage.get<string>(
      STORAGE_KEY_ROOM_AUTH_KEY
    );
    let roomAuthKey: Uint8Array<ArrayBuffer> | null = storedKeyRaw
      ? decodeBase64UrlNoPad(storedKeyRaw)
      : null;
    let shouldPersistKey = false;

    if (parsed.providedKeyBytes !== null) {
      const derivedRoomId = await deriveV2RoomIdFromAuthKey(
        parsed.providedKeyBytes
      );
      if (derivedRoomId !== roomId) {
        return {
          ok: false,
          response: jsonResponse(
            { error: "Room auth key does not match roomId commitment", code: "AUTH_KEY_MISMATCH" },
            401
          ),
        };
      }
      if (roomAuthKey !== null && !constantTimeEquals(roomAuthKey, parsed.providedKeyBytes)) {
        return {
          ok: false,
          response: jsonResponse(
            { error: "Room auth key mismatch", code: "AUTH_KEY_MISMATCH" },
            401
          ),
        };
      }
      if (roomAuthKey === null) {
        roomAuthKey = parsed.providedKeyBytes;
        shouldPersistKey = true;
      }
    }

    if (roomAuthKey === null) {
      return {
        ok: false,
        response: jsonResponse(
          { error: "Room auth key proof required to initialize room", code: "AUTH_KEY_REQUIRED" },
          401
        ),
      };
    }

    const canonical = buildV2AuthCanonicalMessage(
      kind,
      roomId,
      parsed.timestampSec,
      parsed.nonce,
      bodySha256Hex
    );
    const expectedMac = await computeV2HmacBytes(roomAuthKey, canonical);
    if (!constantTimeEquals(expectedMac, parsed.macBytes)) {
      return {
        ok: false,
        response: jsonResponse(
          { error: "Invalid v2 HMAC signature", code: "AUTH_INVALID" },
          401
        ),
      };
    }

    // Check and record replay nonce (backed by DO storage so replays fail across hibernation)
    await this.ensureAuthNoncesLoaded();
    this.pruneExpiredAuthNonces(nowSec);
    if (this.seenAuthNonces.has(parsed.nonce)) {
      return {
        ok: false,
        response: jsonResponse(
          { error: "Replayed v2 HMAC auth nonce", code: "AUTH_REPLAY" },
          401
        ),
      };
    }
    this.seenAuthNonces.set(parsed.nonce, parsed.timestampSec);
    while (this.seenAuthNonces.size > V2_AUTH_NONCE_CACHE_CAP) {
      const oldestKey = this.seenAuthNonces.keys().next().value;
      if (oldestKey === undefined) break;
      this.seenAuthNonces.delete(oldestKey);
    }
    await this.persistAuthNonces();

    if (shouldPersistKey) {
      // Encode back to base64url without padding for DO storage
      let bin = "";
      for (let i = 0; i < roomAuthKey.byteLength; i++) {
        bin += String.fromCharCode(roomAuthKey[i]!);
      }
      const keyB64Url = btoa(bin)
        .replace(/\+/g, "-")
        .replace(/\//g, "_")
        .replace(/=+$/, "");
      await this.state.storage.put(STORAGE_KEY_ROOM_AUTH_KEY, keyB64Url);
      await this.state.storage.setAlarm(this.nowFn() + RING_BUFFER_TTL_MS);
    }

    return { ok: true, hasV2Subprotocol: parsed.hasV2Subprotocol };
  }

  private async ensureAuthNoncesLoaded(): Promise<void> {
    if (this.authNoncesLoaded) return;
    this.authNoncesLoaded = true;
    const stored = await this.state.storage.get<Record<string, number>>(
      STORAGE_KEY_AUTH_NONCES
    );
    if (stored && typeof stored === "object") {
      for (const [nonce, tsSec] of Object.entries(stored)) {
        if (typeof tsSec === "number" && Number.isFinite(tsSec)) {
          this.seenAuthNonces.set(nonce, tsSec);
        }
      }
    }
  }

  private async persistAuthNonces(): Promise<void> {
    const serialized: Record<string, number> = {};
    for (const [nonce, tsSec] of this.seenAuthNonces.entries()) {
      serialized[nonce] = tsSec;
    }
    await this.state.storage.put(STORAGE_KEY_AUTH_NONCES, serialized);
  }

  private pruneExpiredAuthNonces(nowSec: number): void {
    const cutoffSec = nowSec - V2_AUTH_CLOCK_SKEW_SEC;
    for (const [nonce, tsSec] of this.seenAuthNonces.entries()) {
      if (tsSec < cutoffSec) {
        this.seenAuthNonces.delete(nonce);
      }
    }
  }

  private async handleHttpWakeup(
    request: Request,
    roomId: string,
    version: "v1" | "v2" = "v1"
  ): Promise<Response> {
    const rawBodyBytes = await request.arrayBuffer();
    if (rawBodyBytes.byteLength > MAX_FRAME_BYTES * 2) {
      return jsonResponse({ error: "Payload too large" }, 413);
    }

    // Verify v2 HMAC auth BEFORE deducting per-room wakeup rate-limit budget so
    // unauthenticated callers cannot DoS legitimate authenticated peers (P0 #6).
    if (version === "v2") {
      const bodyHash = await sha256Hex(rawBodyBytes);
      const authResult = await this.verifyV2RequestAuth(
        request,
        roomId,
        "WAKEUP",
        bodyHash
      );
      if (!authResult.ok) {
        return authResult.response;
      }
    }

    if (
      !this.consumeRateLimitToken(
        this.wakeupTimestamps,
        MAX_WAKEUP_REQUESTS_PER_MINUTE
      )
    ) {
      return jsonResponse({ error: "Rate limit exceeded" }, 429);
    }

    let parsed: WakeupRequestBody;
    try {
      const decoded = JSON.parse(textDecoder.decode(rawBodyBytes));
      if (!decoded || typeof decoded !== "object" || Array.isArray(decoded)) {
        return jsonResponse({ error: "Invalid JSON body" }, 400);
      }
      parsed = decoded as WakeupRequestBody;
    } catch {
      return jsonResponse({ error: "Invalid JSON body" }, 400);
    }

    let senderTag: string | null = null;
    if (parsed.deviceTag !== undefined) {
      if (typeof parsed.deviceTag !== "string") {
        return jsonResponse({ error: "deviceTag must be a string" }, 400);
      }
      const trimmedTag = parsed.deviceTag.trim();
      if (!isValidDeviceTag(trimmedTag)) {
        return jsonResponse(
          { error: `Invalid deviceTag (expected 1..${MAX_DEVICE_TAG_LENGTH} printable ASCII chars)` },
          400
        );
      }
      senderTag = trimmedTag;
    }

    let refreshedRegisteredToken = false;
    if (parsed.fcmToken !== undefined) {
      if (typeof parsed.fcmToken !== "string") {
        return jsonResponse({ error: "fcmToken must be a string" }, 400);
      }
      const trimmedToken = parsed.fcmToken.trim();
      if (!isValidFcmToken(trimmedToken)) {
        return jsonResponse(
          { error: `Invalid fcmToken (expected 1..${MAX_FCM_TOKEN_LENGTH} printable ASCII chars)` },
          400
        );
      }
      // Prevent open unauthenticated push-relay abuse: /wakeup may only refresh a token
      // that was already registered for this room via a WebSocket connection.
      const existingRegistered = await this.refreshExistingPushTarget(
        trimmedToken,
        senderTag
      );
      if (!existingRegistered) {
        return jsonResponse(
          { error: "fcmToken must be registered via WebSocket session first" },
          403
        );
      }
      refreshedRegisteredToken = true;
    }

    if (parsed.wireFrame !== undefined) {
      if (typeof parsed.wireFrame !== "string") {
        return jsonResponse({ error: "wireFrame must be a string" }, 400);
      }
      const frameBytes = textEncoder.encode(parsed.wireFrame).byteLength;
      if (frameBytes > MAX_FRAME_BYTES) {
        return jsonResponse(
          { error: `wireFrame must be 1..${MAX_FRAME_BYTES} bytes` },
          413
        );
      }
      if (!isValidWireFrame(parsed.wireFrame)) {
        return jsonResponse(
          { error: "Invalid wireFrame: expected base64url ciphertext (>= 28 decoded bytes)" },
          400
        );
      }

      await this.state.storage.put(STORAGE_KEY_ROOM_ID, roomId);
      await this.appendFrameToRingBuffer(parsed.wireFrame);
      this.broadcastExcludingSender(parsed.wireFrame, null);
      const pushedCount = await this.forwardOpaqueFcmWakeups(
        roomId,
        parsed.wireFrame,
        senderTag
      );
      return jsonResponse({ ok: true, pushedCount }, 202);
    }

    return jsonResponse({ ok: true, registered: refreshedRegisteredToken }, 200);
  }

  private async loadActiveRingBuffer(): Promise<BufferedCiphertextFrame[]> {
    const now = this.nowFn();
    const cutoff = now - RING_BUFFER_TTL_MS;
    const stored = await this.state.storage.get<BufferedCiphertextFrame[]>(
      STORAGE_KEY_RING_BUFFER
    );
    if (!Array.isArray(stored) || stored.length === 0) {
      return [];
    }
    const fresh = stored.filter((entry) => entry.storedAtMs > cutoff);
    if (fresh.length !== stored.length) {
      await this.state.storage.put(STORAGE_KEY_RING_BUFFER, fresh);
    }
    return fresh;
  }

  private async appendFrameToRingBuffer(wireFrame: string): Promise<void> {
    const now = this.nowFn();
    const current = await this.loadActiveRingBuffer();
    current.push({ frame: wireFrame, storedAtMs: now });
    const bounded =
      current.length > RING_BUFFER_CAPACITY
        ? current.slice(current.length - RING_BUFFER_CAPACITY)
        : current;

    await this.state.storage.put(STORAGE_KEY_RING_BUFFER, bounded);
    await this.state.storage.setAlarm(now + RING_BUFFER_TTL_MS);
  }

  private broadcastExcludingSender(
    wireFrame: string,
    senderSocket: WebSocket | null
  ): void {
    for (const peer of this.state.getWebSockets()) {
      if (peer === senderSocket) {
        continue;
      }
      try {
        peer.send(wireFrame);
      } catch {
        this.safeClose(peer, 1011, "Peer send failed");
      }
    }
  }

  private async upsertPushTarget(
    fcmToken: string,
    deviceTag: string
  ): Promise<void> {
    if (!isValidFcmToken(fcmToken) || !isValidDeviceTag(deviceTag)) {
      return;
    }
    const now = this.nowFn();
    const cutoff = now - RING_BUFFER_TTL_MS;
    const existing =
      (await this.state.storage.get<StoredPushTarget[]>(
        STORAGE_KEY_PUSH_TARGETS
      )) ?? [];

    const filtered = existing.filter(
      (item) => item.updatedAtMs > cutoff && item.deviceTag !== deviceTag
    );
    filtered.push({
      fcmToken,
      deviceTag,
      updatedAtMs: now,
    });

    const bounded = filtered.slice(-MAX_ROOM_CONNECTIONS);
    await this.state.storage.put(STORAGE_KEY_PUSH_TARGETS, bounded);
    await this.state.storage.setAlarm(now + RING_BUFFER_TTL_MS);
  }

  private async refreshExistingPushTarget(
    fcmToken: string,
    deviceTag: string | null
  ): Promise<boolean> {
    const now = this.nowFn();
    const cutoff = now - RING_BUFFER_TTL_MS;
    const existing =
      (await this.state.storage.get<StoredPushTarget[]>(
        STORAGE_KEY_PUSH_TARGETS
      )) ?? [];

    const active = existing.filter((item) => item.updatedAtMs > cutoff);
    const match = active.find(
      (item) =>
        item.fcmToken === fcmToken &&
        (deviceTag === null || item.deviceTag === deviceTag)
    );
    if (!match) {
      return false;
    }
    match.updatedAtMs = now;
    await this.state.storage.put(STORAGE_KEY_PUSH_TARGETS, active);
    await this.state.storage.setAlarm(now + RING_BUFFER_TTL_MS);
    return true;
  }

  /**
   * Forwards strictly opaque wakeup payloads to FCM when configured, without
   * ever inspecting or decrypting `wireFrame`.
   *
   * FCM HTTP v1 enforces a 4 KB limit on `message.data`. When `wireFrame` fits
   * within 3072 bytes (`wireFrame.length <= 3072`), it is included inline;
   * larger frames (`> 3072` up to `64 KB`) send `{ roomId, wakeOnly: "1" }`
   * without `wireFrame` so FCM never rejects `> 4 KB` messages with HTTP 400.
   */
  private async forwardOpaqueFcmWakeups(
    roomId: string,
    wireFrame: string,
    senderDeviceTag: string | null
  ): Promise<number> {
    if (!this.env.FCM_ENDPOINT || !this.env.FCM_BEARER_TOKEN) {
      return 0;
    }

    const now = this.nowFn();
    const cutoff = now - RING_BUFFER_TTL_MS;
    const targets =
      (await this.state.storage.get<StoredPushTarget[]>(
        STORAGE_KEY_PUSH_TARGETS
      )) ?? [];

    const eligible = targets.filter(
      (t) =>
        t.updatedAtMs > cutoff &&
        isValidFcmToken(t.fcmToken) &&
        (senderDeviceTag === null || t.deviceTag !== senderDeviceTag)
    );
    if (eligible.length === 0) {
      return 0;
    }

    const canInlineWireFrame =
      wireFrame.length <= MAX_FCM_INLINE_WIRE_FRAME_BYTES &&
      textEncoder.encode(wireFrame).byteLength <=
        MAX_FCM_INLINE_WIRE_FRAME_BYTES;

    const dataPayload: Record<string, string> = canInlineWireFrame
      ? { roomId, wireFrame }
      : { roomId, wakeOnly: "1" };

    let delivered = 0;
    await Promise.all(
      eligible.map(async (target) => {
        try {
          const res = await this.fetchFn(this.env.FCM_ENDPOINT!, {
            method: "POST",
            headers: {
              Authorization: `Bearer ${this.env.FCM_BEARER_TOKEN!}`,
              "Content-Type": "application/json; charset=utf-8",
            },
            body: JSON.stringify({
              message: {
                token: target.fcmToken,
                android: { priority: "high" },
                data: dataPayload,
              },
            }),
          });
          if (res.ok) {
            delivered += 1;
          }
        } catch {
          // Best-effort wakeup; encrypted frame remains safely in the 7-day DO ring buffer
        }
      })
    );

    return delivered;
  }

  private readAttachment(ws: WebSocket): SocketAttachment | null {
    if (typeof ws.deserializeAttachment === "function") {
      const raw = ws.deserializeAttachment() as SocketAttachment | null;
      if (raw && typeof raw === "object" && typeof raw.roomId === "string") {
        return raw;
      }
    }
    return null;
  }

  private rejectOversizedOrEmptyFrame(ws: WebSocket, byteLength: number): void {
    const code = byteLength > MAX_FRAME_BYTES ? 1009 : 1007;
    const reason =
      byteLength > MAX_FRAME_BYTES
        ? "Wire frame exceeds 64 KB cap"
        : "Empty wire frame";
    this.safeClose(ws, code, reason);
  }

  private safeClose(ws: WebSocket, code: number, reason: string): void {
    try {
      ws.close(code, reason);
    } catch {
      // Ignore secondary close errors
    }
  }
}

/**
 * Stateless Cloudflare Worker entry point routing `/v1/rooms/:roomId` and
 * HMAC-authenticated `/v2/rooms/:roomId` to `FocalRoomDO`.
 */
export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);

    if (url.pathname === "/health" && request.method === "GET") {
      return jsonResponse({ ok: true, service: "focal-sync-relay", protocols: ["v1", "v2"] }, 200);
    }

    const match = ROOM_ROUTE_REGEX.exec(url.pathname);
    if (!match) {
      return jsonResponse({ error: "Not found" }, 404);
    }

    const version = match[1] as "v1" | "v2";
    const roomId = match[2]!;
    if (!isValidRoomId(roomId)) {
      return jsonResponse(
        { error: "Invalid roomId: expected 64-character lowercase hex" },
        400
      );
    }

    const doName = version === "v2" ? `v2:${roomId}` : roomId;
    const durableObjectId = env.FOCAL_ROOMS.idFromName(doName);
    const roomStub = env.FOCAL_ROOMS.get(durableObjectId);
    return roomStub.fetch(request);
  },
} satisfies ExportedHandler<Env>;
