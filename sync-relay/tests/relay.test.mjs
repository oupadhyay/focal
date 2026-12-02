import assert from "node:assert/strict";
import { describe, it, beforeEach } from "node:test";

import worker, {
  FocalRoomDO,
  MAX_FCM_INLINE_WIRE_FRAME_BYTES,
  MAX_FRAME_BYTES,
  MAX_ROOM_CONNECTIONS,
  MAX_WAKEUP_REQUESTS_PER_MINUTE,
  MAX_WS_FRAMES_PER_MINUTE,
  RATE_LIMIT_WINDOW_MS,
  RING_BUFFER_CAPACITY,
  RING_BUFFER_TTL_MS,
  V2_WS_SUBPROTOCOL,
  buildV2AuthCanonicalMessage,
  deriveV2RoomIdFromAuthKey,
  isValidDeviceTag,
  isValidFcmToken,
  isValidRoomId,
  isValidWireFrame,
  sha256Hex,
} from "../dist/index.js";

function makeOpaqueWireFrame(label) {
  const padded = `focal_iv12bytes_${label}_gcm_tag16bytes_000000`;
  return Buffer.from(padded, "utf8").toString("base64url");
}

async function deriveTestRoomAndKey(secretBytes) {
  const enc = new TextEncoder();
  const baseKey = await globalThis.crypto.subtle.importKey(
    "raw",
    secretBytes,
    "HKDF",
    false,
    ["deriveBits"]
  );
  const salt = enc.encode("focal-sync-v1-salt");
  const roomBits = await globalThis.crypto.subtle.deriveBits(
    { name: "HKDF", hash: "SHA-256", salt, info: enc.encode("focal-room-id-v1") },
    baseKey,
    256
  );
  const keyBits = await globalThis.crypto.subtle.deriveBits(
    { name: "HKDF", hash: "SHA-256", salt, info: enc.encode("focal-aead-key-v1") },
    baseKey,
    256
  );
  const roomId = Buffer.from(roomBits).toString("hex");
  const symKey = await globalThis.crypto.subtle.importKey(
    "raw",
    keyBits,
    { name: "AES-GCM", length: 256 },
    false,
    ["encrypt", "decrypt"]
  );
  return { roomId, symKey };
}

/**
 * Faithful in-memory Cloudflare `WebSocketPair` + Hibernatable `DurableObjectState`
 * harness for deterministic Node.js testing of `FocalRoomDO` and the Worker router.
 */
class MockPairSocket {
  constructor() {
    this.peer = null;
    this.sentMessages = [];
    this.closed = false;
    this.closeCode = null;
    this.closeReason = "";
    this._attachment = null;
  }

  send(data) {
    if (this.closed) {
      throw new Error("Socket is closed");
    }
    if (this.peer) {
      this.peer.receivedFromPeer.push(data);
    }
    this.sentMessages.push(data);
  }

  close(code = 1000, reason = "") {
    this.closed = true;
    this.closeCode = code;
    this.closeReason = reason;
    if (this._onInternalClose) {
      const cb = this._onInternalClose;
      this._onInternalClose = null;
      cb();
    }
  }

  serializeAttachment(value) {
    this._attachment = structuredClone(value);
  }

  deserializeAttachment() {
    return this._attachment ? structuredClone(this._attachment) : null;
  }
}

class MockWebSocketPair {
  constructor() {
    const client = new MockPairSocket();
    const server = new MockPairSocket();
    client.receivedFromPeer = [];
    server.receivedFromPeer = [];
    client.peer = server;
    server.peer = client;
    this[0] = client;
    this[1] = server;
  }
}

globalThis.WebSocketPair = MockWebSocketPair;

class MockDurableObjectStorage {
  constructor() {
    this.map = new Map();
    this.alarmTimeMs = null;
    this.deleteAllCalls = 0;
  }

  async get(key) {
    const val = this.map.get(key);
    return val !== undefined ? structuredClone(val) : undefined;
  }

  async put(key, value) {
    this.map.set(key, structuredClone(value));
  }

  async deleteAll() {
    this.map.clear();
    this.alarmTimeMs = null;
    this.deleteAllCalls += 1;
  }

  async setAlarm(scheduledTime) {
    this.alarmTimeMs =
      typeof scheduledTime === "number"
        ? scheduledTime
        : scheduledTime.getTime();
  }

  async getAlarm() {
    return this.alarmTimeMs;
  }
}

class MockDurableObjectState {
  constructor() {
    this.storage = new MockDurableObjectStorage();
    this.sockets = new Map(); // serverSocket -> tags[]
  }

  acceptWebSocket(ws, tags = []) {
    this.sockets.set(ws, [...tags]);
    ws._onInternalClose = () => {
      this.sockets.delete(ws);
    };
  }

  getWebSockets(tag) {
    const active = [];
    for (const [ws, tags] of this.sockets.entries()) {
      if (ws.closed) {
        continue;
      }
      if (tag === undefined || tags.includes(tag)) {
        active.push(ws);
      }
    }
    return active;
  }
}

function createTestHarness(extraEnv = {}) {
  let currentNowMs = 1_763_400_000_000;
  const fcmRequests = [];
  const roomsByName = new Map();

  const fetchFn = async (url, init) => {
    fcmRequests.push({
      url: String(url),
      method: init?.method ?? "GET",
      headers: init?.headers ?? {},
      body: init?.body ? JSON.parse(String(init.body)) : null,
    });
    return new Response(JSON.stringify({ name: "projects/focal/messages/1" }), {
      status: 200,
    });
  };

  const env = {
    ...extraEnv,
    FOCAL_ROOMS: {
      idFromName(name) {
        return { name };
      },
      get(id) {
        let entry = roomsByName.get(id.name);
        if (!entry) {
          const state = new MockDurableObjectState();
          const instance = new FocalRoomDO(state, env, {
            nowFn: () => currentNowMs,
            fetchFn,
          });
          entry = { state, instance };
          roomsByName.set(id.name, entry);
        }
        return entry.instance;
      },
    },
  };

  return {
    env,
    fcmRequests,
    advanceTimeMs(deltaMs) {
      currentNowMs += deltaMs;
    },
    getNowMs() {
      return currentNowMs;
    },
    getRoomEntry(roomId) {
      const id = env.FOCAL_ROOMS.idFromName(roomId);
      env.FOCAL_ROOMS.get(id);
      return roomsByName.get(roomId);
    },
  };
}

const VALID_ROOM_ID = "a".repeat(64);

async function upgradePeer(env, roomId, headers = {}) {
  const response = await worker.fetch(
    new Request(`https://sync.focal.app/v1/rooms/${roomId}`, {
      method: "GET",
      headers: {
        Upgrade: "websocket",
        ...headers,
      },
    }),
    env
  );
  return {
    response,
    clientSocket: response.webSocket,
    serverSocket: response.webSocket?.peer,
  };
}

describe("Focal Sync Relay — Worker Routing & Validation", () => {
  let harness;
  beforeEach(() => {
    harness = createTestHarness();
  });

  it("validates 64-character lowercase hex roomId strictly", async () => {
    assert.equal(isValidRoomId("0123456789abcdef".repeat(4)), true);
    assert.equal(isValidRoomId("A".repeat(64)), false);
    assert.equal(isValidRoomId("a".repeat(63)), false);
    assert.equal(isValidRoomId("g".repeat(64)), false);

    // Health endpoint
    const healthRes = await worker.fetch(
      new Request("https://sync.focal.app/health"),
      harness.env
    );
    assert.equal(healthRes.status, 200);

    // Invalid short roomId -> 400
    const badShort = await worker.fetch(
      new Request("https://sync.focal.app/v1/rooms/abcd1234", {
        headers: { Upgrade: "websocket" },
      }),
      harness.env
    );
    assert.equal(badShort.status, 400);

    // Uppercase hex roomId -> 400
    const badUpper = await worker.fetch(
      new Request(`https://sync.focal.app/v1/rooms/${"F".repeat(64)}`, {
        headers: { Upgrade: "websocket" },
      }),
      harness.env
    );
    assert.equal(badUpper.status, 400);

    // Unknown route -> 404
    const notFound = await worker.fetch(
      new Request("https://sync.focal.app/v2/other"),
      harness.env
    );
    assert.equal(notFound.status, 404);

    // Missing Upgrade: websocket header -> 426
    const noUpgrade = await worker.fetch(
      new Request(`https://sync.focal.app/v1/rooms/${VALID_ROOM_ID}`),
      harness.env
    );
    assert.equal(noUpgrade.status, 426);
  });
});

describe("FocalRoomDO — Broadcast, Ring Buffer Catch-Up, Limits & TTL", () => {
  let harness;
  beforeEach(() => {
    harness = createTestHarness();
  });

  it("broadcasts opaque frames to all room peers while excluding the sender", async () => {
    const peerA = await upgradePeer(harness.env, VALID_ROOM_ID);
    const peerB = await upgradePeer(harness.env, VALID_ROOM_ID);
    const peerC = await upgradePeer(harness.env, VALID_ROOM_ID);

    assert.equal(peerA.response.status, 101);
    assert.equal(peerB.response.status, 101);
    assert.equal(peerC.response.status, 101);

    const { instance } = harness.getRoomEntry(VALID_ROOM_ID);
    const frame01 = makeOpaqueWireFrame("ciphertext_01");
    await instance.webSocketMessage(peerA.serverSocket, frame01);

    assert.deepEqual(peerA.clientSocket.receivedFromPeer, []);
    assert.deepEqual(peerB.clientSocket.receivedFromPeer, [frame01]);
    assert.deepEqual(peerC.clientSocket.receivedFromPeer, [frame01]);
  });

  it("replays last 100 frames on offline catch-up and purges storage on 7-day TTL alarm", async () => {
    const sender = await upgradePeer(harness.env, VALID_ROOM_ID);
    const { instance, state } = harness.getRoomEntry(VALID_ROOM_ID);

    const frames = [];
    for (let i = 0; i < 105; i++) {
      const f = makeOpaqueWireFrame(`frame_${i}`);
      frames.push(f);
      await instance.webSocketMessage(sender.serverSocket, f);
    }

    // Late-joining offline peer receives exact last 100 frames (frame_5 .. frame_104)
    const catchingUpPeer = await upgradePeer(harness.env, VALID_ROOM_ID);
    assert.equal(
      catchingUpPeer.clientSocket.receivedFromPeer.length,
      RING_BUFFER_CAPACITY
    );
    assert.equal(catchingUpPeer.clientSocket.receivedFromPeer[0], frames[5]);
    assert.equal(catchingUpPeer.clientSocket.receivedFromPeer[99], frames[104]);

    // Advance past 7-day TTL and trigger DO alarm
    assert.ok((await state.storage.getAlarm()) !== null);
    harness.advanceTimeMs(RING_BUFFER_TTL_MS + 1_000);
    await instance.alarm();
    assert.equal(state.storage.deleteAllCalls, 1);

    // Subsequent peer sees zero stale frames
    const postExpiryPeer = await upgradePeer(harness.env, VALID_ROOM_ID);
    assert.deepEqual(postExpiryPeer.clientSocket.receivedFromPeer, []);
  });

  it("enforces the 64 KB max frame size cap and rejects oversized or empty frames", async () => {
    const sender = await upgradePeer(harness.env, VALID_ROOM_ID);
    const receiver = await upgradePeer(harness.env, VALID_ROOM_ID);
    const { instance } = harness.getRoomEntry(VALID_ROOM_ID);

    // Exact 64 KB (65,536 bytes) succeeds
    const exactMaxFrame = "x".repeat(MAX_FRAME_BYTES);
    await instance.webSocketMessage(sender.serverSocket, exactMaxFrame);
    assert.equal(receiver.clientSocket.receivedFromPeer.length, 1);
    assert.equal(sender.serverSocket.closed, false);

    // 64 KB + 1 byte (65,537 bytes) is rejected with code 1009 and NOT broadcast or buffered
    const oversizedFrame = "y".repeat(MAX_FRAME_BYTES + 1);
    await instance.webSocketMessage(sender.serverSocket, oversizedFrame);
    assert.equal(sender.serverSocket.closed, true);
    assert.equal(sender.serverSocket.closeCode, 1009);
    assert.equal(receiver.clientSocket.receivedFromPeer.length, 1);

    // Late peer only receives the valid frame, never the rejected oversized frame
    const latePeer = await upgradePeer(harness.env, VALID_ROOM_ID);
    assert.equal(latePeer.clientSocket.receivedFromPeer.length, 1);
  });

  it("enforces the 16-device per-room connection cap and frees slots on close", async () => {
    const connectedPeers = [];
    for (let i = 0; i < MAX_ROOM_CONNECTIONS; i++) {
      const peer = await upgradePeer(harness.env, VALID_ROOM_ID);
      assert.equal(peer.response.status, 101);
      connectedPeers.push(peer);
    }

    // 17th device must be rejected with 429 Too Many Requests
    const seventeenth = await upgradePeer(harness.env, VALID_ROOM_ID);
    assert.equal(seventeenth.response.status, 429);

    // Disconnect 1st device -> slot opens up immediately
    const { instance } = harness.getRoomEntry(VALID_ROOM_ID);
    await instance.webSocketClose(
      connectedPeers[0].serverSocket,
      1000,
      "Normal close",
      true
    );

    const replacement = await upgradePeer(harness.env, VALID_ROOM_ID);
    assert.equal(replacement.response.status, 101);
  });

  it("forwards opaque ciphertext FCM push wakeups without inspecting plaintext", async () => {
    const fcmHarness = createTestHarness({
      FCM_ENDPOINT: "https://fcm.googleapis.com/v1/projects/focal/messages:send",
      FCM_BEARER_TOKEN: "test-oauth-bearer",
    });

    const androidPeer = await upgradePeer(fcmHarness.env, VALID_ROOM_ID, {
      "X-Focal-Device-Tag": "android-pixel",
      "X-Focal-Fcm-Token": "fcm_reg_token_pixel9",
    });
    const desktopPeer = await upgradePeer(fcmHarness.env, VALID_ROOM_ID, {
      "X-Focal-Device-Tag": "desktop-helium",
    });

    const { instance } = fcmHarness.getRoomEntry(VALID_ROOM_ID);
    const handoffFrame = makeOpaqueWireFrame("handoff_wire_frame");
    const presenceFrame = makeOpaqueWireFrame("android_presence");

    // Desktop sends opaque frame -> triggers FCM wakeup to Android peer
    await instance.webSocketMessage(desktopPeer.serverSocket, handoffFrame);
    assert.equal(fcmHarness.fcmRequests.length, 1);
    assert.deepEqual(fcmHarness.fcmRequests[0].body, {
      message: {
        token: "fcm_reg_token_pixel9",
        android: { priority: "high" },
        data: {
          roomId: VALID_ROOM_ID,
          wireFrame: handoffFrame,
        },
      },
    });

    // Android sends opaque frame -> does NOT send self-wakeup back to Android
    await instance.webSocketMessage(androidPeer.serverSocket, presenceFrame);
    assert.equal(fcmHarness.fcmRequests.length, 1);
  });

  it("guards FCM HTTP v1 wakeup payload size: inlines <= 3072-byte wireFrames and sends wakeOnly for > 3072-byte frames up to 64 KB", async () => {
    assert.equal(MAX_FCM_INLINE_WIRE_FRAME_BYTES, 3072);

    const fcmHarness = createTestHarness({
      FCM_ENDPOINT: "https://fcm.googleapis.com/v1/projects/focal/messages:send",
      FCM_BEARER_TOKEN: "test-oauth-bearer",
    });

    await upgradePeer(fcmHarness.env, VALID_ROOM_ID, {
      "X-Focal-Device-Tag": "android-pixel",
      "X-Focal-Fcm-Token": "fcm_reg_token_pixel9",
    });
    const desktopPeer = await upgradePeer(fcmHarness.env, VALID_ROOM_ID, {
      "X-Focal-Device-Tag": "desktop-helium",
    });

    const { instance } = fcmHarness.getRoomEntry(VALID_ROOM_ID);

    // 1. Exact boundary <= 3072 bytes -> includes wireFrame inline in FCM message.data
    const inlineMaxFrame = "w".repeat(3072);
    await instance.webSocketMessage(desktopPeer.serverSocket, inlineMaxFrame);
    assert.equal(fcmHarness.fcmRequests.length, 1);
    assert.deepEqual(fcmHarness.fcmRequests[0].body, {
      message: {
        token: "fcm_reg_token_pixel9",
        android: { priority: "high" },
        data: {
          roomId: VALID_ROOM_ID,
          wireFrame: inlineMaxFrame,
        },
      },
    });

    // 2. Boundary > 3072 bytes (3074 chars = valid unpadded base64url) -> sends { roomId, wakeOnly: "1" } WITHOUT wireFrame
    const overLimitFrame = "x".repeat(3074);
    await instance.webSocketMessage(desktopPeer.serverSocket, overLimitFrame);
    assert.equal(fcmHarness.fcmRequests.length, 2);
    assert.deepEqual(fcmHarness.fcmRequests[1].body, {
      message: {
        token: "fcm_reg_token_pixel9",
        android: { priority: "high" },
        data: {
          roomId: VALID_ROOM_ID,
          wakeOnly: "1",
        },
      },
    });
    assert.equal(
      "wireFrame" in fcmHarness.fcmRequests[1].body.message.data,
      false
    );

    // 3. Maximum 64 KB frame via HTTP /wakeup -> sends { roomId, wakeOnly: "1" } WITHOUT wireFrame and buffers frame for WS catch-up
    const maxRelayFrame = "z".repeat(MAX_FRAME_BYTES);
    const wakeupRes = await worker.fetch(
      new Request(`https://sync.focal.app/v1/rooms/${VALID_ROOM_ID}/wakeup`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          deviceTag: "desktop-helium",
          wireFrame: maxRelayFrame,
        }),
      }),
      fcmHarness.env
    );
    assert.equal(wakeupRes.status, 202);
    assert.equal(fcmHarness.fcmRequests.length, 3);
    assert.deepEqual(fcmHarness.fcmRequests[2].body, {
      message: {
        token: "fcm_reg_token_pixel9",
        android: { priority: "high" },
        data: {
          roomId: VALID_ROOM_ID,
          wakeOnly: "1",
        },
      },
    });

    // Catching-up peer still receives all 3 full frames from the DO ring buffer
    const catchUpPeer = await upgradePeer(fcmHarness.env, VALID_ROOM_ID);
    assert.equal(catchUpPeer.clientSocket.receivedFromPeer.length, 3);
    assert.equal(catchUpPeer.clientSocket.receivedFromPeer[2], maxRelayFrame);
  });

  it("relays end-to-end AES-256-GCM frames derived from shared HKDF secret", async () => {
    const sharedSecret = globalThis.crypto.getRandomValues(new Uint8Array(32));
    const desktopKeys = await deriveTestRoomAndKey(sharedSecret);
    const androidKeys = await deriveTestRoomAndKey(sharedSecret);
    assert.equal(desktopKeys.roomId, androidKeys.roomId);

    const desktopConn = await upgradePeer(harness.env, desktopKeys.roomId);
    const { instance } = harness.getRoomEntry(desktopKeys.roomId);

    const enc = new TextEncoder();
    const iv = globalThis.crypto.getRandomValues(new Uint8Array(12));
    const envelope = {
      seq: 1,
      senderId: "desktop-chrome",
      timestampMs: Date.now(),
      event: {
        type: "tab_handoff",
        url: "https://focal.app/continuity",
        title: "Focal Continuity",
        spaceId: "personal",
      },
    };
    const ctWithTag = new Uint8Array(
      await globalThis.crypto.subtle.encrypt(
        {
          name: "AES-GCM",
          iv,
          additionalData: enc.encode(desktopKeys.roomId),
          tagLength: 128,
        },
        desktopKeys.symKey,
        enc.encode(JSON.stringify(envelope))
      )
    );
    const wireBytes = new Uint8Array(12 + ctWithTag.byteLength);
    wireBytes.set(iv, 0);
    wireBytes.set(ctWithTag, 12);
    const wireFrame = Buffer.from(wireBytes).toString("base64url");

    await instance.webSocketMessage(desktopConn.serverSocket, wireFrame);

    // Android comes online later, receives ring-buffer catch-up frame, and decrypts it
    const androidConn = await upgradePeer(harness.env, androidKeys.roomId);
    assert.equal(androidConn.clientSocket.receivedFromPeer.length, 1);

    const rxBytes = new Uint8Array(
      Buffer.from(androidConn.clientSocket.receivedFromPeer[0], "base64url")
    );
    const ptBuffer = await globalThis.crypto.subtle.decrypt(
      {
        name: "AES-GCM",
        iv: rxBytes.slice(0, 12),
        additionalData: enc.encode(androidKeys.roomId),
        tagLength: 128,
      },
      androidKeys.symKey,
      rxBytes.slice(12)
    );
    const decrypted = JSON.parse(new TextDecoder().decode(ptBuffer));
    assert.deepEqual(decrypted, envelope);
  });

  it("rejects malformed, non-base64url, or <28-byte wireFrames on WS (1007) and /wakeup (400)", async () => {
    assert.equal(isValidWireFrame("a".repeat(38)), true); // 28 decoded bytes
    assert.equal(isValidWireFrame("a".repeat(36)), false); // 27 decoded bytes (< 28)
    assert.equal(isValidWireFrame("a".repeat(41)), false); // len % 4 === 1
    assert.equal(isValidWireFrame('{"plaintext":"json"}'.repeat(3)), false);
    assert.equal(isValidWireFrame("a".repeat(40) + "=="), false); // '=' padding rejected
    assert.equal(isValidWireFrame("a".repeat(40) + "+/"), false); // standard base64 chars rejected

    const receiver = await upgradePeer(harness.env, VALID_ROOM_ID);
    const { instance } = harness.getRoomEntry(VALID_ROOM_ID);

    for (const badFrame of [
      "too_short_frame",
      '{"hello":"world","padding":"01234567890123456789"}',
      "A".repeat(41),
      "A".repeat(40) + "==",
    ]) {
      const badPeer = await upgradePeer(harness.env, VALID_ROOM_ID);
      await instance.webSocketMessage(badPeer.serverSocket, badFrame);
      assert.equal(badPeer.serverSocket.closed, true);
      assert.equal(badPeer.serverSocket.closeCode, 1007);

      const wakeupRes = await worker.fetch(
        new Request(`https://sync.focal.app/v1/rooms/${VALID_ROOM_ID}/wakeup`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ wireFrame: badFrame }),
        }),
        harness.env
      );
      assert.equal(wakeupRes.status, 400);
    }

    assert.equal(receiver.clientSocket.receivedFromPeer.length, 0);
  });

  it("enforces sliding-window per-room rate limits on WS frames (1008) and /wakeup (429)", async () => {
    const sender = await upgradePeer(harness.env, VALID_ROOM_ID);
    const { instance } = harness.getRoomEntry(VALID_ROOM_ID);
    const validFrame = makeOpaqueWireFrame("rate_limit_frame");

    for (let i = 0; i < MAX_WS_FRAMES_PER_MINUTE; i++) {
      await instance.webSocketMessage(sender.serverSocket, validFrame);
      assert.equal(sender.serverSocket.closed, false);
    }

    // 121st frame within 1 minute closes the abusive socket with 1008
    await instance.webSocketMessage(sender.serverSocket, validFrame);
    assert.equal(sender.serverSocket.closed, true);
    assert.equal(sender.serverSocket.closeCode, 1008);

    // Advancing past sliding window restores capacity
    harness.advanceTimeMs(RATE_LIMIT_WINDOW_MS + 1);
    const recoveredPeer = await upgradePeer(harness.env, VALID_ROOM_ID);
    await instance.webSocketMessage(recoveredPeer.serverSocket, validFrame);
    assert.equal(recoveredPeer.serverSocket.closed, false);

    // HTTP /wakeup rate limit (30 req/min)
    for (let i = 0; i < MAX_WAKEUP_REQUESTS_PER_MINUTE; i++) {
      const res = await worker.fetch(
        new Request(`https://sync.focal.app/v1/rooms/${VALID_ROOM_ID}/wakeup`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ wireFrame: validFrame }),
        }),
        harness.env
      );
      assert.equal(res.status, 202);
    }

    const rateLimited = await worker.fetch(
      new Request(`https://sync.focal.app/v1/rooms/${VALID_ROOM_ID}/wakeup`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ wireFrame: validFrame }),
      }),
      harness.env
    );
    assert.equal(rateLimited.status, 429);

    // Advancing past window restores /wakeup
    harness.advanceTimeMs(RATE_LIMIT_WINDOW_MS + 1);
    const afterWindow = await worker.fetch(
      new Request(`https://sync.focal.app/v1/rooms/${VALID_ROOM_ID}/wakeup`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ wireFrame: validFrame }),
      }),
      harness.env
    );
    assert.equal(afterWindow.status, 202);
  });

  it("validates fcmToken/deviceTag and prevents unauthenticated /wakeup FCM token injection", async () => {
    assert.equal(isValidFcmToken("valid_fcm:token-123"), true);
    assert.equal(isValidFcmToken(""), false);
    assert.equal(isValidFcmToken("has space"), false);
    assert.equal(isValidFcmToken("a".repeat(4097)), false);
    assert.equal(isValidDeviceTag("pixel-9-pro"), true);
    assert.equal(isValidDeviceTag("x".repeat(129)), false);
    assert.equal(isValidDeviceTag("bad\nheader"), false);

    const fcmHarness = createTestHarness({
      FCM_ENDPOINT: "https://fcm.googleapis.com/v1/projects/focal/messages:send",
      FCM_BEARER_TOKEN: "test-oauth-bearer",
    });

    // Invalid WS upgrade headers -> 400
    const badTagWs = await upgradePeer(fcmHarness.env, VALID_ROOM_ID, {
      "X-Focal-Device-Tag": "d".repeat(129),
    });
    assert.equal(badTagWs.response.status, 400);

    const badTokenWs = await upgradePeer(fcmHarness.env, VALID_ROOM_ID, {
      "X-Focal-Device-Tag": "android-1",
      "X-Focal-Fcm-Token": "bad token with spaces",
    });
    assert.equal(badTokenWs.response.status, 400);

    // Unauthenticated HTTP /wakeup cannot register an arbitrary new fcmToken (prevents push relay abuse)
    const injectedWakeup = await worker.fetch(
      new Request(`https://sync.focal.app/v1/rooms/${VALID_ROOM_ID}/wakeup`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          deviceTag: "attacker",
          fcmToken: "victim_unregistered_fcm_token",
          wireFrame: makeOpaqueWireFrame("spam"),
        }),
      }),
      fcmHarness.env
    );
    assert.equal(injectedWakeup.status, 403);
    assert.equal(fcmHarness.fcmRequests.length, 0);

    // Invalid fcmToken format in /wakeup -> 400
    const badWakeupToken = await worker.fetch(
      new Request(`https://sync.focal.app/v1/rooms/${VALID_ROOM_ID}/wakeup`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          deviceTag: "android-pixel",
          fcmToken: "t".repeat(4097),
        }),
      }),
      fcmHarness.env
    );
    assert.equal(badWakeupToken.status, 400);

    // Once registered via WS, refreshing that same fcmToken via /wakeup succeeds cleanly (200)
    const legitWs = await upgradePeer(fcmHarness.env, VALID_ROOM_ID, {
      "X-Focal-Device-Tag": "android-pixel",
      "X-Focal-Fcm-Token": "legit_registered_fcm_token",
    });
    assert.equal(legitWs.response.status, 101);

    const refreshRes = await worker.fetch(
      new Request(`https://sync.focal.app/v1/rooms/${VALID_ROOM_ID}/wakeup`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          deviceTag: "android-pixel",
          fcmToken: "legit_registered_fcm_token",
        }),
      }),
      fcmHarness.env
    );
    assert.equal(refreshRes.status, 200);
  });

  it("enforces v2 HMAC room authentication on /v2/rooms/:roomId WS upgrades and /wakeup", async () => {
    const authKey = new Uint8Array(32);
    for (let i = 0; i < 32; i++) authKey[i] = (i * 11 + 5) & 0xff;
    const roomIdV2 = await deriveV2RoomIdFromAuthKey(authKey);
    const keyB64Url = Buffer.from(authKey).toString("base64url");

    async function signV2(kind, tsSec, nonce, bodyHash) {
      const canonical = buildV2AuthCanonicalMessage(kind, roomIdV2, tsSec, nonce, bodyHash);
      const hmacKey = await globalThis.crypto.subtle.importKey(
        "raw",
        authKey,
        { name: "HMAC", hash: "SHA-256" },
        false,
        ["sign"]
      );
      const sig = await globalThis.crypto.subtle.sign(
        "HMAC",
        hmacKey,
        new TextEncoder().encode(canonical)
      );
      return `${tsSec}.${nonce}.${Buffer.from(sig).toString("base64url")}`;
    }

    const nowSec = Math.floor(harness.getNowMs() / 1000);

    // 1. Unauthenticated /v2 WS upgrade rejected with 401
    const unauthWs = await worker.fetch(
      new Request(`https://sync.focal.app/v2/rooms/${roomIdV2}`, {
        headers: { Upgrade: "websocket" },
      }),
      harness.env
    );
    assert.equal(unauthWs.status, 401);

    // 2. Wrong roomAuthKey commitment rejected with 401 (prevents squatting)
    const rogueKey = new Uint8Array(32).fill(0x42);
    const token1 = await signV2("WS", nowSec, "nonce_rogue_1234");
    const wrongKeyWs = await worker.fetch(
      new Request(`https://sync.focal.app/v2/rooms/${roomIdV2}`, {
        headers: {
          Upgrade: "websocket",
          "Sec-WebSocket-Protocol": `${V2_WS_SUBPROTOCOL}, focal-auth.${token1}, focal-key.${Buffer.from(rogueKey).toString("base64url")}`,
        },
      }),
      harness.env
    );
    assert.equal(wrongKeyWs.status, 401);

    // 3. Valid first WS connection with self-certifying key proof succeeds (101) & echoes focal-sync-v2
    const initToken = await signV2("WS", nowSec, "nonce_init_00001");
    const okWs1 = await worker.fetch(
      new Request(`https://sync.focal.app/v2/rooms/${roomIdV2}`, {
        headers: {
          Upgrade: "websocket",
          "Sec-WebSocket-Protocol": `${V2_WS_SUBPROTOCOL}, focal-auth.${initToken}, focal-key.${keyB64Url}`,
        },
      }),
      harness.env
    );
    assert.equal(okWs1.status, 101);
    assert.equal(okWs1.headers.get("Sec-WebSocket-Protocol"), V2_WS_SUBPROTOCOL);

    // 4. Replaying the exact same nonce is rejected (401 AUTH_REPLAY)
    const replayWs = await worker.fetch(
      new Request(`https://sync.focal.app/v2/rooms/${roomIdV2}`, {
        headers: {
          Upgrade: "websocket",
          "Sec-WebSocket-Protocol": `${V2_WS_SUBPROTOCOL}, focal-auth.${initToken}`,
        },
      }),
      harness.env
    );
    assert.equal(replayWs.status, 401);

    // 5. Subsequent WS connection WITHOUT focal-key succeeds using DO's persisted auth key
    const secondToken = await signV2("WS", nowSec, "nonce_second_002");
    const okWs2 = await worker.fetch(
      new Request(`https://sync.focal.app/v2/rooms/${roomIdV2}`, {
        headers: {
          Upgrade: "websocket",
          "Sec-WebSocket-Protocol": `${V2_WS_SUBPROTOCOL}, focal-auth.${secondToken}`,
        },
      }),
      harness.env
    );
    assert.equal(okWs2.status, 101);

    // 6. Expired timestamp (> 300s skew) rejected with 401
    const staleToken = await signV2("WS", nowSec - 600, "nonce_stale_0003");
    const staleWs = await worker.fetch(
      new Request(`https://sync.focal.app/v2/rooms/${roomIdV2}`, {
        headers: {
          Upgrade: "websocket",
          "Sec-WebSocket-Protocol": `${V2_WS_SUBPROTOCOL}, focal-auth.${staleToken}`,
        },
      }),
      harness.env
    );
    assert.equal(staleWs.status, 401);

    // 7. /v2/rooms/:roomId/wakeup binds request body SHA-256 via X-Focal-Auth
    const wakeupBody = JSON.stringify({ wireFrame: makeOpaqueWireFrame("v2_wakeup_ok") });
    const wakeupBytes = new TextEncoder().encode(wakeupBody);
    const bodyHash = await sha256Hex(wakeupBytes);
    const wakeupToken = await signV2("WAKEUP", nowSec, "nonce_wakeup_004", bodyHash);

    // Tampered body with same MAC -> 401
    const tamperedWakeup = await worker.fetch(
      new Request(`https://sync.focal.app/v2/rooms/${roomIdV2}/wakeup`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Focal-Auth": wakeupToken,
        },
        body: JSON.stringify({ wireFrame: makeOpaqueWireFrame("v2_tampered") }),
      }),
      harness.env
    );
    assert.equal(tamperedWakeup.status, 401);

    // Untampered body with matching MAC -> 202
    const validWakeup = await worker.fetch(
      new Request(`https://sync.focal.app/v2/rooms/${roomIdV2}/wakeup`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Focal-Auth": wakeupToken,
        },
        body: wakeupBody,
      }),
      harness.env
    );
    assert.equal(validWakeup.status, 202);

    // 8. Replay nonce persists across Durable Object hibernation (fresh DO instance on same storage)
    const { state: existingState } = harness.getRoomEntry(roomIdV2);
    const hibernatedDo = new FocalRoomDO(existingState, harness.env, {
      nowFn: () => harness.getNowMs(),
    });
    const postHibernateReplay = await hibernatedDo.fetch(
      new Request(`https://sync.focal.app/v2/rooms/${roomIdV2}`, {
        headers: {
          Upgrade: "websocket",
          "Sec-WebSocket-Protocol": `${V2_WS_SUBPROTOCOL}, focal-auth.${initToken}`,
        },
      })
    );
    assert.equal(postHibernateReplay.status, 401);

    // 9. Unauthenticated invalid /v2/.../wakeup flood must NOT exhaust authenticated rate-limit budget
    for (let i = 0; i < 40; i++) {
      const junkRes = await worker.fetch(
        new Request(`https://sync.focal.app/v2/rooms/${roomIdV2}/wakeup`, {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "X-Focal-Auth": `1.${nowSec}.badnonce_${i}.AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA`,
          },
          body: wakeupBody,
        }),
        harness.env
      );
      assert.equal(junkRes.status, 401);
    }
    const postFloodToken = await signV2("WAKEUP", nowSec, "nonce_post_flood_005", bodyHash);
    const postFloodValid = await worker.fetch(
      new Request(`https://sync.focal.app/v2/rooms/${roomIdV2}/wakeup`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Focal-Auth": postFloodToken,
        },
        body: wakeupBody,
      }),
      harness.env
    );
    assert.equal(postFloodValid.status, 202);
  });
});
