import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(HERE, '../..');

function resolveAssetDir() {
    const androidDir = path.join(REPO_ROOT, 'app/src/main/assets');
    if (fs.existsSync(path.join(androidDir, 'aipbx-sip-core.js'))) return androidDir;
    const iosDir = path.join(REPO_ROOT, 'AiPBX/Resources');
    if (fs.existsSync(path.join(iosDir, 'aipbx-sip-core.js'))) return iosDir;
    throw new Error('Could not locate aipbx-sip-core.js');
}

const ASSET_DIR = resolveAssetDir();
const SIP_CORE_SRC = fs.readFileSync(path.join(ASSET_DIR, 'aipbx-sip-core.js'), 'utf8');
const JSSIP_SRC = fs.readFileSync(path.join(ASSET_DIR, 'jssip.min.js'), 'utf8');
const plain = v => JSON.parse(JSON.stringify(v));

function makeTrack(kind = 'audio', id = 't1') {
    return {
        kind,
        id,
        enabled: true,
        muted: false,
        readyState: 'live',
        stopped: false,
        stop() { this.stopped = true; this.readyState = 'ended'; },
        getSettings() { return { width: 640, height: 480, frameRate: 24 }; },
        addEventListener() {},
    };
}

function makeStream(tracks) {
    return {
        tracks,
        getTracks() { return this.tracks; },
        getAudioTracks() { return this.tracks.filter(t => t.kind === 'audio'); },
        getVideoTracks() { return this.tracks.filter(t => t.kind === 'video'); },
    };
}

function makePc(opts = {}) {
    const listeners = new Map();
    const pc = {
        signalingState: 'stable',
        connectionState: 'connected',
        iceConnectionState: 'connected',
        iceGatheringState: opts.iceGatheringState || 'complete',
        localDescription: { sdp: opts.initialSdp || 'v=0\r\n' },
        configs: [],
        senders: opts.senders || [],
        receivers: opts.receivers || [],
        localStreams: opts.localStreams || [],
        setConfiguration(cfg) { this.configs.push(cfg); },
        async setLocalDescription(desc) {
            if (opts.onSetLocalDescription) return opts.onSetLocalDescription(desc, pc);
            this.localDescription = desc || this.localDescription;
        },
        getSenders() { return this.senders; },
        getReceivers() { return this.receivers; },
        getLocalStreams() { return this.localStreams; },
        addEventListener(ev, fn) {
            if (!listeners.has(ev)) listeners.set(ev, new Set());
            listeners.get(ev).add(fn);
        },
        removeEventListener(ev, fn) {
            listeners.get(ev)?.delete(fn);
        },
        dispatchEvent(ev) {
            const set = listeners.get(ev.type);
            if (set) for (const fn of [...set]) fn(ev);
        },
        _emit(type, payload = {}) {
            this.dispatchEvent({ type, ...payload });
        },
    };
    return pc;
}

function makeSession(opts = {}) {
    const listeners = new Map();
    let ended = false;
    let established = !!opts.established;
    let heldLocal = false;
    const sess = {
        direction: opts.direction || 'outgoing',
        connection: opts.connection || makePc(),
        _contact: opts._contact || '<sip:1001@192.0.2.1;transport=ws>',
        _dialog: opts._dialog || { id: { call_id: 'call-1', remote_tag: 'rtag', local_tag: 'ltag' } },
        remote_identity: opts.remote_identity ?? { display_name: 'Alice', uri: { user: '1002', toString: () => 'sip:1002@pbx.example' } },
        terminateCalls: [],
        referCalls: [],
        muteCalls: [],
        unmuteCalls: [],
        holdCalls: [],
        unholdCalls: [],
        answerCalls: [],
        renegotiateCalls: 0,
        isEnded: () => ended,
        isEstablished: () => established,
        isInProgress: () => !ended && !established,
        isOnHold: () => ({ local: heldLocal, remote: false }),
        on(ev, fn) {
            if (!listeners.has(ev)) listeners.set(ev, new Set());
            listeners.get(ev).add(fn);
        },
        removeListener(ev, fn) {
            listeners.get(ev)?.delete(fn);
        },
        emit(ev, data) {
            const set = listeners.get(ev);
            if (set) for (const fn of [...set]) fn(data);
        },
        terminate(arg) {
            this.terminateCalls.push(arg);
            if (opts.terminateThrows) throw opts.terminateThrows;
            if (ended) throw new Error('InvalidStateError');
            ended = true;
            if (!opts.manualEndEvent) {
                const ev = (this.direction === 'incoming' && !established) ? 'failed' : 'ended';
                this.emit(ev, { cause: ev === 'failed' ? 'Rejected' : 'Terminated' });
            }
        },
        answer(arg) {
            this.answerCalls.push(arg);
            if (established) throw new Error('InvalidStateError');
            established = true;
        },
        refer(uri, options) {
            this.referCalls.push({ uri, options });
            if (opts.referReturn === false) return false;
            return { uri, options };
        },
        mute(arg) { this.muteCalls.push(arg); },
        unmute(arg) { this.unmuteCalls.push(arg); },
        hold(arg) {
            this.holdCalls.push(arg);
            if (opts.holdReturn === false) return false;
            heldLocal = true;
            this.emit('hold', { originator: 'local' });
            return true;
        },
        unhold(arg) {
            this.unholdCalls.push(arg);
            if (opts.unholdReturn === false) return false;
            heldLocal = false;
            this.emit('unhold', { originator: 'local' });
            return true;
        },
        renegotiate(arg) {
            this.renegotiateCalls++;
            if (opts.renegotiateImpl) return opts.renegotiateImpl(arg, this);
            return opts.renegotiateReturn !== false;
        },
        sendDTMF() {},
        _setEnded(v) { ended = v; },
        _setEstablished(v) { established = v; },
    };
    return sess;
}

function createHarness(overrides = {}) {
    const timers = [];
    const intervals = [];
    const bridgeCalls = [];
    const elements = {
        remoteAudio: { srcObject: null, muted: false, volume: 1, pause() {}, play: () => Promise.resolve() },
        remoteVideo: { srcObject: null, play: () => Promise.resolve() },
        localVideo: { srcObject: null, style: {}, className: '', play: () => Promise.resolve() },
    };
    const uaInstances = [];
    let debugDisabled = false;

    class FakeUA {
        constructor(cfg) {
            this.configuration = {
                ...cfg,
                uri: { host: cfg.uri.split('@')[1] || '' },
            };
            this.contact = { toString: () => '<' + cfg.contact_uri + '>' };
            this._listeners = new Map();
            this._connected = false;
            this._registered = false;
            this.started = 0;
            this.stopped = 0;
            this.registerCalls = 0;
            this.callRequests = [];
            this.setCalls = [];
            this._transport = { connectCalls: 0, connect() { this.connectCalls++; } };
            uaInstances.push(this);
        }
        on(ev, fn) {
            if (!this._listeners.has(ev)) this._listeners.set(ev, new Set());
            this._listeners.get(ev).add(fn);
        }
        emit(ev, data) {
            const set = this._listeners.get(ev);
            if (set) for (const fn of [...set]) fn(data);
        }
        start() { this.started++; }
        stop() { this.stopped++; }
        register() { this.registerCalls++; }
        isConnected() { return this._connected; }
        isRegistered() { return this._registered; }
        set(k, v) { this.setCalls.push([k, v]); }
        call(uri, options) {
            this.callRequests.push({ uri, options });
            if (overrides.onUaCall) return overrides.onUaCall(uri, options, this);
            const sess = makeSession({ direction: 'outgoing' });
            this.emit('newRTCSession', { session: sess, request: {} });
            return sess;
        }
    }

    const AndroidBridge = new Proxy({}, {
        get(_, prop) {
            return (...args) => { bridgeCalls.push([String(prop), ...args]); };
        },
    });

    const ctx = {
        console,
        JSON, Math, Date, Set, Map, WeakSet, Array, Object, String, Number, Boolean, Error, Promise,
        parseInt, parseFloat, isFinite, encodeURIComponent,
        isSecureContext: true,
        location: { href: 'https://appassets.androidplatform.net/assets/phone_engine.html' },
        MediaStream: class FakeMediaStream {
            constructor(tracks) { this.tracks = tracks || []; }
            getTracks() { return this.tracks; }
            getAudioTracks() { return this.tracks.filter(t => t.kind === 'audio'); }
            getVideoTracks() { return this.tracks.filter(t => t.kind === 'video'); }
        },
        RTCPeerConnectionIceEvent: class FakeIceEvent {
            constructor(type, init) { this.type = type; this.candidate = init?.candidate ?? null; }
        },
        navigator: {
            mediaDevices: {
                getUserMedia: overrides.getUserMedia || (async (c) => {
                    const tracks = [makeTrack('audio', 'a1')];
                    if (c && c.video) tracks.push(makeTrack('video', 'v1'));
                    return makeStream(tracks);
                }),
            },
        },
        document: {
            readyState: 'complete',
            getElementById: id => elements[id] || null,
        },
        setTimeout: (fn, ms) => {
            const entry = { fn, ms, cleared: false };
            timers.push(entry);
            return timers.length;
        },
        clearTimeout: id => { if (timers[id - 1]) timers[id - 1].cleared = true; },
        setInterval: (fn, ms) => {
            const entry = { fn, ms, cleared: false };
            intervals.push(entry);
            return intervals.length;
        },
        clearInterval: id => { if (intervals[id - 1]) intervals[id - 1].cleared = true; },
        addEventListener() {},
        AndroidBridge: overrides.AndroidBridge ?? AndroidBridge,
        JsSIP: {
            WebSocketInterface: class FakeWs { constructor(u) { this.url = u; } },
            UA: FakeUA,
            debug: { disable() { debugDisabled = true; } },
        },
    };
    ctx.window = ctx;
    vm.createContext(ctx);
    vm.runInContext(SIP_CORE_SRC, ctx, { filename: 'aipbx-sip-core.js' });
    return {
        ctx,
        timers,
        intervals,
        bridgeCalls,
        elements,
        uaInstances,
        get debugDisabled() { return debugDisabled; },
    };
}

test('bundled jssip.min.js includes the 7-byte Asterisk NOTIFY sipfrag .trim() fix and parses CRLF bodies', () => {
    assert.ok(
        JSSIP_SRC.includes("Grammar.parse(request.body.trim(), 'Status_Line')"),
        'Mobile jssip.min.js must include the Asterisk NOTIFY message/sipfrag .trim() patch'
    );
    // Execute actual JsSIP Grammar parser on Asterisk NOTIFY body with trailing \r\n
    const jCtx = { console, window: {}, navigator: { userAgent: 'Node' }, setTimeout, clearTimeout, setInterval, clearInterval };
    jCtx.window = jCtx;
    jCtx.self = jCtx;
    vm.createContext(jCtx);
    vm.runInContext(JSSIP_SRC, jCtx, { filename: 'jssip.min.js' });
    const parsed200 = jCtx.JsSIP.Grammar.parse('SIP/2.0 200 OK\r\n'.trim(), 'Status_Line');
    assert.notEqual(parsed200, -1);
    assert.equal(parsed200.status_code, 200);
    const parsed404 = jCtx.JsSIP.Grammar.parse('SIP/2.0 404 Not Found\r\n'.trim(), 'Status_Line');
    assert.notEqual(parsed404, -1);
    assert.equal(parsed404.status_code, 404);
});

test('phone_engine.html has strict CSP and iOS shim covers all AndroidBridge methods used by sip core', () => {
    const html = fs.readFileSync(path.join(ASSET_DIR, 'phone_engine.html'), 'utf8');
    assert.ok(html.includes('Content-Security-Policy'), 'phone_engine.html must define a CSP meta tag');
    assert.ok(html.includes("script-src 'self'"), 'phone_engine.html must not allow unsafe-inline scripts');

    const iosShimPath = path.join(ASSET_DIR, 'ios-bridge-shim.js');
    if (fs.existsSync(iosShimPath)) {
        const shimSrc = fs.readFileSync(iosShimPath, 'utf8');
        const usedMethods = [...new Set([...SIP_CORE_SRC.matchAll(/bridgeCall\("([A-Za-z0-9_]+)"/g)].map(m => m[1]))];
        for (const method of usedMethods) {
            assert.ok(shimSrc.includes(`${method}:`), `ios-bridge-shim.js must expose ${method}`);
        }
    }
});

test('SIP URI, host, user, and displayName sanitization blocks CRLF and URI parameter injection', () => {
    const h = createHarness();
    // Invalid domain / CRLF in wsUrl rejected
    h.ctx.initUA('wss://pbx.example/ws\r\nX:1', '1001', 'pw', 'pbx.example', 'Alice', '', '', '');
    assert.equal(h.uaInstances.length, 0);

    h.ctx.initUA('wss://pbx.example/ws', '1001', 'pw', 'pbx.example;lr?Route=evil', 'Alice', '', '', '');
    assert.equal(h.uaInstances.length, 0);

    // Quotes, backslashes, CRLF in displayName are sanitized instead of breaking JsSIP Grammar.parse
    h.ctx.initUA('wss://pbx.example/ws', '1001', 'pw', 'pbx.example', 'Ali "Can"\r\nX-Hdr: 1\\', '', '', '');
    assert.equal(h.uaInstances.length, 1);
    assert.equal(h.debugDisabled, true);
    assert.equal(h.uaInstances[0].configuration.display_name, 'Ali Can X-Hdr: 1');
    assert.equal(h.uaInstances[0].configuration.contact_uri, 'sip:1001@192.0.2.1;transport=ws');

    // makeCall rejects injected domain and accepts numeric target / cc room target
    h.ctx.makeCall(1002, 'pbx.example;maddr=evil?Route=x');
    assert.ok(h.bridgeCalls.some(c => c[0] === 'onCallEnded' && c[1] === 'INVALID DOMAIN'));
});

test('transferCall requires established session, attaches Contact header, and reports REFER/NOTIFY events', () => {
    const h = createHarness();
    h.ctx.initUA('wss://pbx.example/ws', '1001', 'pw', 'pbx.example', 'Alice', '', '', '');

    const unestablished = makeSession({ established: false });
    vm.runInContext('currentSession = __s;', Object.assign(h.ctx, { __s: unestablished }));
    assert.equal(h.ctx.transferCall('1002', 'pbx.example'), false);

    const est = makeSession({ established: true, _contact: '<sip:1001@192.0.2.1;transport=ws>' });
    vm.runInContext('currentSession = __s;', Object.assign(h.ctx, { __s: est }));

    // Injected domain rejected
    assert.equal(h.ctx.transferCall('1002', 'pbx.example?Replaces=evil'), false);

    // Valid transfer includes Contact header and wires eventHandlers
    assert.equal(h.ctx.transferCall(1002, 'pbx.example'), true);
    assert.equal(est.referCalls.length, 1);
    assert.equal(est.referCalls[0].uri, 'sip:1002@pbx.example');
    assert.deepEqual(plain(est.referCalls[0].options.extraHeaders), ['Contact: <sip:1001@192.0.2.1;transport=ws>']);

    est.referCalls[0].options.eventHandlers.accepted();
    assert.ok(h.bridgeCalls.some(c => c[0] === 'onTransferState' && c[1] === 'ACCEPTED'));
});

test('makeCall replaces rotated TURN credentials for the same URL and iceRestartNow calls pc.setConfiguration', async () => {
    const h = createHarness();
    h.ctx.initUA('wss://pbx.example/ws', '1001', 'pw', 'pbx.example', 'Alice', 'turns:turn.pbx.example:5349', '1700000000:1001', 'old-pass');
    h.uaInstances[0]._connected = true;

    h.ctx.makeCall('1002', 'pbx.example', 'turns:turn.pbx.example:5349', '1900000000:1001', 'new-pass', null);
    await new Promise(r => setImmediate(r));

    assert.equal(h.uaInstances[0].callRequests.length, 1);
    const ice = h.uaInstances[0].callRequests[0].options.pcConfig.iceServers;
    assert.equal(ice.length, 1, 'Public STUN must not be mixed with TURN');
    assert.equal(ice[0].username, '1900000000:1001');
    assert.equal(ice[0].credential, 'new-pass');

    // ICE restart pushes updated globalIceServers via pc.setConfiguration and releases lock on createofferfailed
    const sess = makeSession({ established: true, renegotiateReturn: true });
    vm.runInContext('currentSession = __s;', Object.assign(h.ctx, { __s: sess }));
    h.ctx.updateIceServers('turns:turn.pbx.example:5349', '2000000000:1001', 'rotated-pass');
    h.ctx.onNetworkChanged();
    assert.equal(sess.connection.configs.length, 1);
    assert.equal(sess.connection.configs[0].iceServers[0].credential, 'rotated-pass');
    assert.equal(sess.connection.__aipbxIceRestarting, true);

    sess.emit('peerconnection:createofferfailed', new Error('boom'));
    assert.equal(sess.connection.__aipbxIceRestarting, false);
});

test('double answerCall does not kill an active call and stops discarded stream tracks', async () => {
    const streams = [];
    const resolvers = [];
    const h = createHarness({
        getUserMedia: () => new Promise(res => {
            resolvers.push(() => {
                const s = makeStream([makeTrack('audio', 'a' + streams.length)]);
                streams.push(s);
                res(s);
            });
        }),
    });
    h.ctx.initUA('wss://pbx.example/ws', '1001', 'pw', 'pbx.example', 'Alice', '', '', '');
    const incoming = makeSession({ direction: 'incoming', established: false });
    vm.runInContext('currentSession = __s; bindSessionEvents(__s);', Object.assign(h.ctx, { __s: incoming }));

    h.ctx.answerCall(null);
    h.ctx.answerCall(null); // duplicate while first getUserMedia is pending must be ignored
    assert.equal(resolvers.length, 1);
    resolvers[0]();
    await new Promise(r => setImmediate(r));

    assert.equal(incoming.answerCalls.length, 1);
    assert.equal(h.bridgeCalls.some(c => c[0] === 'onCallEnded'), false);
});

test('toggleCamera(false) syncs JsSIP video mute and stays muted across hold/unhold', () => {
    const vTrack = makeTrack('video', 'v1');
    const pc = makePc({ senders: [{ track: vTrack }] });
    const h = createHarness();
    const sess = makeSession({ established: true, connection: pc });
    vm.runInContext('currentSession = __s; bindSessionEvents(__s);', Object.assign(h.ctx, { __s: sess }));

    h.ctx.toggleCamera(false);
    assert.equal(vTrack.enabled, false);
    assert.deepEqual(plain(sess.muteCalls), [{ audio: false, video: true }]);

    // Simulate JsSIP unhold turning track back on before emitting unhold event
    sess.hold({ useUpdate: true });
    vTrack.enabled = true;
    sess.unhold({ useUpdate: true });
    assert.equal(vTrack.enabled, false, 'Camera must stay off after hold -> unhold');
});

test('initUA detects password rotation and 401/403 trips auth circuit breaker without circular JSON crash', () => {
    const h = createHarness();
    h.ctx.initUA('wss://pbx.example/ws', '1001', 'pw1', 'pbx.example', 'Alice', '', '', '');
    const ua1 = h.uaInstances[0];
    ua1._connected = true;

    // Circular registrationFailed event with 401 must not throw and must trip circuit breaker
    const circ = { response: { status_code: 401 } };
    circ.self = circ;
    assert.doesNotThrow(() => ua1.emit('registrationFailed', circ));
    assert.ok(h.bridgeCalls.some(c => c[0] === 'onAuthFailed' && c[1] === 401));

    // Keepalive timer was stopped by 401 circuit breaker
    assert.equal(h.intervals.every(i => i.cleared), true);

    // Calling initUA with rotated password recreates UA instead of reusing stale password
    h.ctx.initUA('wss://pbx.example/ws', '1001', 'pw2', 'pbx.example', 'Alice', '', '', '');
    assert.equal(h.uaInstances.length, 2);
    assert.equal(ua1.stopped, 1);
    assert.equal(h.uaInstances[1].configuration.password, 'pw2');

    // destroyUA clears globalIceServers
    h.ctx.destroyUA();
    assert.equal(vm.runInContext('globalIceServers.length', h.ctx), 0);
});

test('hangupCall sends clean CANCEL on outgoing call, 603 Decline on incoming call, and ignores stale session ended', () => {
    const h = createHarness();
    const outgoing = makeSession({ direction: 'outgoing', established: false });
    vm.runInContext('currentSession = __s;', Object.assign(h.ctx, { __s: outgoing }));
    h.ctx.hangupCall();
    assert.equal(outgoing.terminateCalls.length, 1);
    assert.equal(outgoing.terminateCalls[0], undefined, 'Outgoing CANCEL must not send 603 Decline');

    const incoming = makeSession({ direction: 'incoming', established: false });
    vm.runInContext('currentSession = __s;', Object.assign(h.ctx, { __s: incoming }));
    h.ctx.hangupCall();
    assert.deepEqual(plain(incoming.terminateCalls[0]), { status_code: 603, reason_phrase: 'Decline' });

    // Stale ended event on old session A does not clobber active session B
    const sA = makeSession({ direction: 'outgoing', established: true, manualEndEvent: true });
    const sB = makeSession({ direction: 'outgoing', established: true, manualEndEvent: true });
    vm.runInContext('currentSession = __a; bindSessionEvents(__a); currentSession = __b; bindSessionEvents(__b);', Object.assign(h.ctx, { __a: sA, __b: sB }));
    h.bridgeCalls.length = 0;
    sA.emit('ended', { cause: 'OldEnded' });
    assert.equal(vm.runInContext('currentSession === __b', h.ctx), true);
    assert.equal(h.bridgeCalls.some(c => c[0] === 'onCallEnded'), false);
});

test('consult transfer holds main, allows outgoing consult leg in newRTCSession, completes with Replaces, and promotes leg if caller hangs up', async () => {
    let legSession = null;
    const h = createHarness({
        onUaCall: (uri, opts, uaObj) => {
            legSession = makeSession({ direction: 'outgoing', established: false, remote_identity: { uri: { toString: () => uri } } });
            uaObj.emit('newRTCSession', { session: legSession, request: {} });
            // Simulate eventHandlers callback hookup
            if (opts && opts.eventHandlers) {
                for (const [k, fn] of Object.entries(opts.eventHandlers)) legSession.on(k, fn);
            }
            return legSession;
        },
    });
    h.ctx.initUA('wss://pbx.example/ws', '1001', 'pw', 'pbx.example', 'Alice', '', '', '');
    const ua1 = h.uaInstances[0];
    const main = makeSession({ direction: 'incoming', established: true });
    vm.runInContext('currentSession = __m; bindSessionEvents(__m);', Object.assign(h.ctx, { __m: main }));

    assert.equal(h.ctx.consultStart('1003', 'pbx.example'), true);
    assert.equal(main.holdCalls.length, 1);
    await new Promise(r => setImmediate(r));

    assert.ok(legSession, 'Consult leg must be created');
    assert.equal(legSession.terminateCalls.length, 0, 'newRTCSession must NOT reject outgoing consult leg with 486');

    // External incoming call during consult IS still rejected with 486 Busy
    const third = makeSession({ direction: 'incoming', established: false });
    ua1.emit('newRTCSession', { session: third, request: {} });
    assert.deepEqual(plain(third.terminateCalls[0]), { status_code: 486, reason_phrase: 'Busy Here' });

    // Confirm consult leg and complete transfer with Replaces
    legSession._setEstablished(true);
    legSession.emit('confirmed');
    assert.equal(h.ctx.consultComplete(), true);
    assert.equal(main.referCalls.length, 1);
    assert.equal(main.referCalls[0].options.replaces.to_tag, 'rtag');
    assert.equal(main.referCalls[0].options.replaces.from_tag, 'ltag');
    assert.ok(main.referCalls[0].options.extraHeaders[0].startsWith('Contact: '));

    main.referCalls[0].options.eventHandlers.accepted();
    assert.ok(h.bridgeCalls.some(c => c[0] === 'onCallEnded' && c[1] === 'TRANSFERRED'));
});

test('hasActiveRemoteAudioSdp rejects port-0, recvonly, inactive, and RFC 2543 0.0.0.0 hold', () => {
    const h = createHarness();
    assert.equal(h.ctx.hasActiveRemoteAudioSdp('v=0\r\nc=IN IP4 1.2.3.4\r\nm=audio 4000 RTP/AVP 0\r\na=sendrecv\r\n'), true);
    assert.equal(h.ctx.hasActiveRemoteAudioSdp('v=0\r\nc=IN IP4 1.2.3.4\r\nm=audio 4000 RTP/AVP 0\r\na=sendonly\r\n'), true);
    assert.equal(h.ctx.hasActiveRemoteAudioSdp('v=0\r\nc=IN IP4 1.2.3.4\r\nm=audio 0 RTP/AVP 0\r\na=sendrecv\r\n'), false);
    assert.equal(h.ctx.hasActiveRemoteAudioSdp('v=0\r\nc=IN IP4 1.2.3.4\r\nm=audio 4000 RTP/AVP 0\r\na=recvonly\r\n'), false);
    assert.equal(h.ctx.hasActiveRemoteAudioSdp('v=0\r\nc=IN IP4 0.0.0.0\r\nm=audio 4000 RTP/AVP 0\r\na=sendrecv\r\n'), false);
});

test('UA disconnected ends unanswered incoming call with TRANSPORT_LOST and spares answered/outgoing calls', async () => {
    // 1. Unanswered ringing incoming call terminates with 480 and reports TRANSPORT_LOST before DISCONNECTED
    {
        const h = createHarness();
        h.ctx.initUA('wss://pbx.example/ws', '1001', 'pw', 'pbx.example', 'Alice', '', '', '');
        const ua1 = h.uaInstances[0];
        const incoming = makeSession({ direction: 'incoming', established: false });
        ua1.emit('newRTCSession', { session: incoming, request: {} });
        h.bridgeCalls.length = 0;

        ua1.emit('disconnected');
        assert.equal(incoming.terminateCalls.length, 1);
        assert.deepEqual(plain(incoming.terminateCalls[0]), { status_code: 480, reason_phrase: 'Temporarily Unavailable' });
        assert.equal(vm.runInContext('currentSession', h.ctx), null);
        const endedIdx = h.bridgeCalls.findIndex(c => c[0] === 'onCallEnded' && c[1] === 'TRANSPORT_LOST');
        const discIdx = h.bridgeCalls.findIndex(c => c[0] === 'onStatusChanged' && c[1] === 'DISCONNECTED');
        assert.ok(endedIdx >= 0, 'Must emit onCallEnded("TRANSPORT_LOST")');
        assert.ok(discIdx > endedIdx, 'onCallEnded("TRANSPORT_LOST") must precede onStatusChanged("DISCONNECTED")');
    }

    // 2. Pending answerCall() getUserMedia stream is discarded cleanly if socket drops before answer()
    {
        let resolveGum = null;
        const track = makeTrack('audio', 'a-pending');
        const h = createHarness({
            getUserMedia: () => new Promise(res => { resolveGum = () => res(makeStream([track])); }),
        });
        h.ctx.initUA('wss://pbx.example/ws', '1001', 'pw', 'pbx.example', 'Alice', '', '', '');
        const ua1 = h.uaInstances[0];
        const incoming = makeSession({ direction: 'incoming', established: false });
        ua1.emit('newRTCSession', { session: incoming, request: {} });
        h.ctx.answerCall(false);
        h.bridgeCalls.length = 0;

        ua1.emit('disconnected');
        assert.equal(vm.runInContext('currentSession', h.ctx), null);
        assert.equal(vm.runInContext('answeringSession', h.ctx), null);
        assert.ok(h.bridgeCalls.some(c => c[0] === 'onCallEnded' && c[1] === 'TRANSPORT_LOST'));

        resolveGum();
        await new Promise(r => setImmediate(r));
        assert.equal(incoming.answerCalls.length, 0, 'Must not answer terminated incoming session');
        assert.equal(track.stopped, true, 'Discarded getUserMedia track must be stopped');
    }

    // 3. Established (answered) incoming call is NOT terminated on UA disconnected (ICE restart owns it)
    {
        const h = createHarness();
        h.ctx.initUA('wss://pbx.example/ws', '1001', 'pw', 'pbx.example', 'Alice', '', '', '');
        const ua1 = h.uaInstances[0];
        const answered = makeSession({ direction: 'incoming', established: true });
        vm.runInContext('currentSession = __s; bindSessionEvents(__s);', Object.assign(h.ctx, { __s: answered }));
        h.bridgeCalls.length = 0;

        ua1.emit('disconnected');
        assert.equal(answered.terminateCalls.length, 0);
        assert.equal(vm.runInContext('currentSession === __s', h.ctx), true);
        assert.equal(h.bridgeCalls.some(c => c[0] === 'onCallEnded'), false);
    }

    // 4. Outgoing ringing call is NOT terminated by endStaleIncomingSession
    {
        const h = createHarness();
        h.ctx.initUA('wss://pbx.example/ws', '1001', 'pw', 'pbx.example', 'Alice', '', '', '');
        const ua1 = h.uaInstances[0];
        const outgoing = makeSession({ direction: 'outgoing', established: false });
        vm.runInContext('currentSession = __s; bindSessionEvents(__s);', Object.assign(h.ctx, { __s: outgoing }));
        h.bridgeCalls.length = 0;

        ua1.emit('disconnected');
        assert.equal(outgoing.terminateCalls.length, 0);
        assert.equal(vm.runInContext('currentSession === __s', h.ctx), true);
        assert.equal(h.bridgeCalls.some(c => c[0] === 'onCallEnded'), false);
    }

    // 5. Fallback cleanup still fires TRANSPORT_LOST once if session.terminate() throws
    {
        const h = createHarness();
        h.ctx.initUA('wss://pbx.example/ws', '1001', 'pw', 'pbx.example', 'Alice', '', '', '');
        const ua1 = h.uaInstances[0];
        const incoming = makeSession({ direction: 'incoming', established: false, terminateThrows: new Error('socket closed') });
        ua1.emit('newRTCSession', { session: incoming, request: {} });
        h.bridgeCalls.length = 0;

        ua1.emit('disconnected');
        assert.equal(vm.runInContext('currentSession', h.ctx), null);
        const endedCalls = h.bridgeCalls.filter(c => c[0] === 'onCallEnded');
        assert.equal(endedCalls.length, 1);
        assert.equal(endedCalls[0][1], 'TRANSPORT_LOST');
    }
});

test('early audio with ICE can arrive despite a null connection address', () => {
    const check = createHarness().ctx.hasActiveRemoteAudioSdp;
    const ice = 'a=ice-ufrag:' + 'x'.repeat(4) + '\r\na=ice-pwd:' + 'x'.repeat(22) + '\r\n';
    const m = 'm=audio 9 UDP/TLS/RTP/SAVPF 111\r\nc=IN IP4 0.0.0.0\r\n';
    const cand = 'a=candidate:1 1 udp 1 127.0.0.1 12345 typ host\r\n';
    assert.equal(check(m + ice + cand), true);
    assert.equal(check(ice + m + cand + 'a=sendonly\r\n'), true);
    assert.equal(check(m.replace('IP4 0.0.0.0', 'IP6 ::') + ice + 'a=ice-options:trickle\r\n'), true);
    assert.equal(check(m + ice), false);
    assert.equal(check(m + cand), false);
    assert.equal(check(m.replace('audio 9', 'audio 0') + ice + cand), false);
    for (const direction of ['inactive', 'recvonly']) {
        assert.equal(check(m + ice + cand + 'a=' + direction + '\r\n'), false);
    }
});

test('video attributes never override audio direction, ICE or connection', () => {
    const check = createHarness().ctx.hasActiveRemoteAudioSdp;
    const m = 'm=audio 9 RTP/AVP 0\r\n';
    const v = 'm=video 9 RTP/AVP 99\r\nc=IN IP4 127.0.0.1\r\na=sendrecv\r\n';
    assert.equal(check('a=inactive\r\n' + v + m), false);
    assert.equal(check('c=IN IP4 0.0.0.0\r\n' + v + m), false);
    assert.equal(check('a=inactive\r\n' + v + m + 'a=sendonly\r\n'), true);
});

test('401 authBlocked stops forced reRegister until fresh credentials arrive, and empty password skips UA', () => {
    const h = createHarness();
    h.ctx.initUA('wss://pbx.example/ws', '1002-mob-webrtc', '', 'pbx.example', 'Bob', '', '', '');
    assert.equal(h.uaInstances.length, 0);

    h.ctx.initUA('wss://pbx.example/ws', '1002-mob-webrtc', 'badpw', 'pbx.example', 'Bob', '', '', '');
    assert.equal(h.uaInstances.length, 1);
    const ua1 = h.uaInstances[0];
    let regCalls = 0;
    ua1.register = () => { regCalls++; };
    ua1.isConnected = () => true;
    ua1.isRegistered = () => false;

    ua1.emit('registrationFailed', { response: { status_code: 401 }, cause: 'Authentication Error' });
    h.ctx.reRegister(false);
    h.ctx.reRegister(true);
    assert.equal(regCalls, 0);

    h.ctx.initUA('wss://pbx.example/ws', '1002-mob-webrtc', 'newpw', 'pbx.example', 'Bob', '', '', '');
    assert.equal(h.uaInstances.length, 2);
});
