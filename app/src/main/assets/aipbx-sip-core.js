/*
 * AiPBX Shared Mobile SIP/WebRTC Core (Android + iOS)
 *
 * Canonical file shared byte-for-byte between:
 *   - AiPBX-Android/app/src/main/assets/aipbx-sip-core.js
 *   - AiPBX-ios/AiPBX/Resources/aipbx-sip-core.js
 *
 * Platform wrappers (phone_engine.html) provide:
 *   - #remoteAudio, #remoteVideo, #localVideo DOM elements
 *   - jssip.min.js loaded prior to this script
 *   - window.AndroidBridge (native on Android, WKScriptMessageHandler shim on iOS)
 */

var ua = null;
var currentSession = null;
var globalIceServers = [];
var globalTurnExpiryMs = 0;
var outgoingCallToken = 0;
var answerToken = 0;
var answeringSession = null;
var currentConfigKey = "";
var currentCredentialSig = "";
var uaState = "IDLE"; // IDLE | CONNECTING | CONNECTED | DISCONNECTED
var uaConnectingSince = 0;
var authBlocked = false;
var keepaliveTimer = null;

// The network changed during a call: renew ICE once the SIP socket is back.
var pendingIceRestart = null; // WeakSet / Array of sessions needing ICE restart
var iceRetryTimers = [];
var MAX_ICE_RESTART_RETRIES = 10;

// Attended / consultation transfer state.
var CONSULT_RING_TIMEOUT_MS = 25000;
var CONSULT_COMPLETE_TIMEOUT_MS = 15000;
var consult = null;          // { main, leg, target, answered, completing, ringTimer, completeTimer, token }
var consultCreating = false;
var consultToken = 0;
var cameraSwitching = false;
var holdRetryTimer = null;

var HOST_RE = /^(\[[0-9A-Fa-f:]+\]|[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*)(?::\d{1,5})?$/;

function bridgeCall(method) {
    try {
        var b = window.AndroidBridge;
        if (!b || typeof b[method] !== 'function') return undefined;
        var args = [];
        for (var i = 1; i < arguments.length; i++) {
            args.push(arguments[i]);
        }
        return b[method].apply(b, args);
    } catch (e) {
        return undefined;
    }
}

function log(msg) {
    bridgeCall("log", String(msg == null ? "" : msg));
}

function maskTarget(val) {
    var s = String(val == null ? "" : val).trim();
    if (s.length <= 4) return s ? "***" : "";
    return "***" + s.slice(-4);
}

function sanitizeSipHost(host) {
    var h = String(host == null ? "" : host).trim();
    if (!h || /[\r\n\x00-\x1f\x7f\s@<>;"'?\\]/.test(h) || !HOST_RE.test(h)) return "";
    return h;
}

function sanitizeSipUser(user) {
    return String(user == null ? "" : user).trim().replace(/[^A-Za-z0-9._+-]/g, "");
}

function sanitizeDisplayName(name) {
    return String(name == null ? "" : name)
        .replace(/[\r\n\x00-\x1f\x7f"\\<>]/g, " ")
        .replace(/\s+/g, " ")
        .trim()
        .slice(0, 64);
}

function sanitizeDialTarget(target, allowChatRoom) {
    var rawTarget = String(target == null ? "" : target).trim();
    if (allowChatRoom && /^cc[0-9]+$/.test(rawTarget)) return rawTarget;
    return rawTarget.replace(/[^0-9*#+]/g, "");
}

function isValidWsUrl(wsUrl) {
    var u = String(wsUrl == null ? "" : wsUrl).trim();
    if (!u || /[\r\n\x00-\x1f\x7f\s]/.test(u)) return false;
    if (!/^wss?:\/\/[^\/?#\s@]+(\/[^\s]*)?$/i.test(u)) return false;
    return true;
}

// Non-cryptographic in-memory change detector for credential rotation checks (never logged).
function credentialFingerprint(password, displayName) {
    var s = String(password == null ? "" : password) + "\x1f" + String(displayName == null ? "" : displayName);
    var h1 = 0x811c9dc5;
    var h2 = 0x01000193;
    for (var i = 0; i < s.length; i++) {
        var c = s.charCodeAt(i);
        h1 = Math.imul(h1 ^ c, 0x01000193) >>> 0;
        h2 = Math.imul(h2 ^ (c + i), 0x85ebca6b) >>> 0;
    }
    return s.length + ":" + h1.toString(16) + ":" + h2.toString(16);
}

// Normalizes TURN URL(s) from either an array or a space/comma-separated string.
function normalizeTurnUrls(turnUrl) {
    var list = Array.isArray(turnUrl)
        ? turnUrl
        : (typeof turnUrl === 'string' ? turnUrl.split(/[\s,]+/) : []);
    var seen = {};
    var out = [];
    for (var i = 0; i < list.length; i++) {
        var u = String(list[i] || '').trim();
        if (u && !seen[u]) {
            seen[u] = true;
            out.push(u);
        }
    }
    return out;
}

function parseTurnExpiryMs(turnUser) {
    var m = /^(\d{9,12}):/.exec(String(turnUser == null ? "" : turnUser).trim());
    if (!m) return 0;
    var sec = parseInt(m[1], 10);
    return isFinite(sec) && sec > 0 ? sec * 1000 : 0;
}

function isTurnExpired(leadMs) {
    if (!globalTurnExpiryMs) return false;
    return Date.now() + (leadMs || 0) >= globalTurnExpiryMs;
}

// Replaces (never discards) TURN credentials when refreshed; drops Google STUN when TURN is present.
function updateIceServers(turnUrl, turnUser, turnPass) {
    var urls = normalizeTurnUrls(turnUrl);
    var user = String(turnUser == null ? "" : turnUser).trim();
    var pass = String(turnPass == null ? "" : turnPass);
    if (urls.length > 0 && user && pass) {
        var nextExpiry = parseTurnExpiryMs(user);
        globalTurnExpiryMs = nextExpiry;
        globalIceServers = [{ urls: urls, username: user, credential: pass }];
    } else if (globalIceServers.length === 0) {
        globalTurnExpiryMs = 0;
        globalIceServers = [{ urls: "stun:stun.l.google.com:19302" }];
    }
    return globalIceServers.slice();
}

function stopStreamTracks(stream) {
    if (!stream || typeof stream.getTracks !== 'function') return;
    stream.getTracks().forEach(function(t) {
        try { t.stop(); } catch (e) {}
    });
}

function trackSessionLocalStream(session, stream) {
    if (!session || !stream) return;
    if (!session._aipbxLocalStreams) session._aipbxLocalStreams = [];
    if (session._aipbxLocalStreams.indexOf(stream) === -1) {
        session._aipbxLocalStreams.push(stream);
    }
}

function acquireMediaStream(constraints, timeoutMs) {
    var waitMs = timeoutMs || 10000;
    if (!navigator.mediaDevices || typeof navigator.mediaDevices.getUserMedia !== 'function') {
        var msg = "navigator.mediaDevices.getUserMedia unavailable (isSecureContext=" + window.isSecureContext + ", href=" + location.href + ")";
        log(msg);
        return Promise.reject(new Error(msg));
    }
    log("Acquiring local media stream (audio=" + !!(constraints && constraints.audio) + ", video=" + !!(constraints && constraints.video) + ")");
    return new Promise(function(resolve, reject) {
        var settled = false;
        var timer = setTimeout(function() {
            if (settled) return;
            settled = true;
            var err = new Error("getUserMedia timed out after " + waitMs + " ms");
            err.name = "TimeoutError";
            log(err.message);
            reject(err);
        }, waitMs);

        navigator.mediaDevices.getUserMedia(constraints).then(function(stream) {
            if (settled) {
                log("Discarding late getUserMedia stream resolved after timeout");
                stopStreamTracks(stream);
                return;
            }
            settled = true;
            clearTimeout(timer);
            log("Acquired local media stream (" + stream.getTracks().length + " track(s))");
            resolve(stream);
        }).catch(function(err) {
            if (settled) return;
            settled = true;
            clearTimeout(timer);
            log("getUserMedia failed: " + ((err && err.name) ? (err.name + ": " + err.message) : String(err)));
            reject(err);
        });
    });
}

function getActiveSessions() {
    var list = [];
    if (currentSession && !(currentSession.isEnded && currentSession.isEnded())) {
        list.push(currentSession);
    }
    if (consult) {
        if (consult.main && !(consult.main.isEnded && consult.main.isEnded()) && list.indexOf(consult.main) === -1) {
            list.push(consult.main);
        }
        if (consult.leg && !(consult.leg.isEnded && consult.leg.isEnded()) && list.indexOf(consult.leg) === -1) {
            list.push(consult.leg);
        }
    }
    return list;
}

function hasActiveCall() {
    return getActiveSessions().length > 0;
}

function clearIceRetryTimers() {
    for (var i = 0; i < iceRetryTimers.length; i++) {
        clearTimeout(iceRetryTimers[i]);
    }
    iceRetryTimers = [];
}

function markSessionPendingIceRestart(session) {
    if (!session) return;
    if (!pendingIceRestart) pendingIceRestart = [];
    if (pendingIceRestart.indexOf(session) === -1) pendingIceRestart.push(session);
}

function unmarkSessionPendingIceRestart(session) {
    if (!pendingIceRestart || !session) return;
    var idx = pendingIceRestart.indexOf(session);
    if (idx !== -1) pendingIceRestart.splice(idx, 1);
    if (pendingIceRestart.length === 0) pendingIceRestart = null;
}

function isSessionPendingIceRestart(session) {
    return !!(pendingIceRestart && session && pendingIceRestart.indexOf(session) !== -1);
}

function isPcClosed(pc) {
    return !pc || pc.signalingState === "closed" || pc.connectionState === "closed";
}

// A new path for the call's audio: a re-INVITE with fresh ICE credentials, so the media
// moves to the new network (Wi-Fi <-> mobile) instead of staying on the dead one.
// JsSIP 3.1 sends the offer as soon as setLocalDescription resolves; on a restart the
// gathering state still reads "complete" from the old round, so the offer would leave
// without candidates and Asterisk answers without ICE ("Media Renegotiation Failed", the
// call drops). The local description is held until a relay candidate is in it or the new
// gathering is done (4 s at most). Same logic as webrtc_ice.js on the web.
function iceRestartSession(s, reason, attempt) {
    var tries = attempt || 0;
    if (!s || (s.isEnded && s.isEnded()) || !isSessionPendingIceRestart(s)) {
        unmarkSessionPendingIceRestart(s);
        return;
    }
    var pc = s.connection;
    if (isPcClosed(pc)) {
        unmarkSessionPendingIceRestart(s);
        return;
    }
    if (!(s.isEstablished && s.isEstablished()) || !ua || !(ua.isConnected && ua.isConnected())) return;
    if (pc.__aipbxIceRestarting) return;
    pc.__aipbxIceRestarting = true;

    // Push refreshed TURN/ICE servers into the existing RTCPeerConnection before restarting ICE.
    if (typeof pc.setConfiguration === 'function' && globalIceServers.length > 0) {
        try {
            pc.setConfiguration({ iceServers: globalIceServers });
        } catch (e) {
            log("pc.setConfiguration skipped: " + e);
        }
    }

    var orig = pc.setLocalDescription;
    var sawGathering = false;
    var restored = false;
    var guardTimer = null;

    function onState() { if (pc.iceGatheringState === "gathering") sawGathering = true; }
    pc.addEventListener("icegatheringstatechange", onState);

    function onOfferFailed() { restore(); }
    if (typeof s.on === 'function') {
        s.on("peerconnection:createofferfailed", onOfferFailed);
    }

    function cleanup() {
        clearTimeout(guardTimer);
        guardTimer = null;
        pc.removeEventListener("icegatheringstatechange", onState);
        if (typeof s.removeListener === 'function') {
            try { s.removeListener("peerconnection:createofferfailed", onOfferFailed); } catch (e) {}
        }
        pc.__aipbxIceRestarting = false;
    }

    function restore() {
        if (restored) return;
        restored = true;
        if (pc.setLocalDescription === setLocalDescription) pc.setLocalDescription = orig;
        cleanup();
    }

    function setLocalDescription() {
        clearTimeout(guardTimer);
        guardTimer = null;
        if (pc.setLocalDescription === setLocalDescription) pc.setLocalDescription = orig;
        var args = arguments;
        return Promise.resolve().then(function() { return orig.apply(pc, args); }).then(function() {
            return new Promise(function(resolve) {
                var t0 = Date.now();
                (function poll() {
                    if (isPcClosed(pc)) {
                        cleanup();
                        return resolve();
                    }
                    var sdp = (pc.localDescription && pc.localDescription.sdp) || "";
                    if (/ typ relay /.test(sdp) || (sawGathering && pc.iceGatheringState === "complete") || Date.now() - t0 > 4000) {
                        cleanup();
                        return resolve();
                    }
                    setTimeout(poll, 50);
                })();
            });
        }).catch(function(error) {
            cleanup();
            throw error;
        });
    }

    pc.setLocalDescription = setLocalDescription;
    // Safety net: if createOffer rejects without calling setLocalDescription, release lock within 5s.
    guardTimer = setTimeout(function() {
        if (pc.__aipbxIceRestarting && pc.setLocalDescription === setLocalDescription) {
            log("ICE restart safety restore after createOffer stall");
            restore();
        }
    }, 5000);

    try {
        if (s.renegotiate({ rtcOfferConstraints: { iceRestart: true } })) {
            unmarkSessionPendingIceRestart(s);
            log("ICE restart (" + reason + ")");
        } else {
            restore();
            if (tries < MAX_ICE_RESTART_RETRIES) {
                var delay = Math.min(350 * (tries + 1), 2000);
                var tid = setTimeout(function() {
                    if (isSessionPendingIceRestart(s) && !(s.isEnded && s.isEnded())) {
                        iceRestartSession(s, reason, tries + 1);
                    }
                }, delay);
                iceRetryTimers.push(tid);
            } else {
                unmarkSessionPendingIceRestart(s);
                log("ICE restart aborted after " + MAX_ICE_RESTART_RETRIES + " retries");
            }
        }
    } catch (e) {
        restore();
        log("ICE restart failed: " + e);
    }
}

function iceRestartNow(reason) {
    clearIceRetryTimers();
    if (!pendingIceRestart || pendingIceRestart.length === 0) return;
    var list = pendingIceRestart.slice();
    for (var i = 0; i < list.length; i++) {
        iceRestartSession(list[i], reason, 0);
    }
}

// Called by the app when the default network changes.
function onNetworkChanged() {
    var active = getActiveSessions();
    if (active.length === 0) return;
    for (var i = 0; i < active.length; i++) {
        markSessionPendingIceRestart(active[i]);
    }
    iceRestartNow("network changed");
}

// JsSIP 3.1 waits for ICE gathering to finish before it sends the SDP; an unreachable
// TURN address can hold that for seconds. Shortly after the first relay candidate (at
// most 3 s after the first candidate) gathering is ended with what there is.
function capIceGathering(pc) {
    if (pc.__aipbxIceCap) return;  // the handlers attach more than once per call
    pc.__aipbxIceCap = true;
    var done = false, timer = null;
    function clearCapTimer() {
        if (timer !== null) {
            clearTimeout(timer);
            timer = null;
        }
    }
    function finish() {
        clearCapTimer();
        if (done || isPcClosed(pc) || pc.iceGatheringState === "complete") return;
        done = true;
        try { pc.dispatchEvent(new RTCPeerConnectionIceEvent("icecandidate", { candidate: null })); } catch (e) {}
    }
    pc.addEventListener("icegatheringstatechange", function() {
        if (pc.iceGatheringState === "gathering") {
            done = false;
            clearCapTimer();
        } else if (pc.iceGatheringState === "complete") {
            done = true;
            clearCapTimer();
        }
    });
    pc.addEventListener("connectionstatechange", function() {
        if (pc.connectionState === "closed") {
            done = true;
            clearCapTimer();
        }
    });
    pc.addEventListener("icecandidate", function(e) {
        if (!e.candidate) {
            done = true;
            clearCapTimer();
            return;
        }
        if (done) return;
        if (/ typ relay /.test(e.candidate.candidate || "")) {
            clearCapTimer();
            timer = setTimeout(finish, 300);
        } else if (timer === null) {
            timer = setTimeout(finish, 3000);
        }
    });
}

window.onerror = function(msg, url, lineNo, columnNo, error) {
    log("JS Exception: " + msg + " at line " + lineNo + ":" + columnNo);
    return false;
};

if (typeof window.addEventListener === 'function') {
    window.addEventListener('unhandledrejection', function(event) {
        var r = event && event.reason;
        log("Unhandled Promise Rejection: " + (r && r.message ? r.message : String(r)));
    });
}

function notifyEngineReady() {
    log("Phone engine HTML DOM ready. isSecureContext=" + window.isSecureContext + ", mediaDevices=" + (typeof navigator.mediaDevices));
    bridgeCall("onEngineReady");
}

if (document.readyState === 'complete' || document.readyState === 'interactive') {
    setTimeout(notifyEngineReady, 50);
} else {
    window.addEventListener('DOMContentLoaded', notifyEngineReady);
}

// Stops all local media tracks owned by a session without necessarily clearing shared DOM elements.
function stopSessionTracks(session) {
    if (!session) return;
    if (session._tracksStopped) return;
    session._tracksStopped = true;
    if (session.connection) {
        try {
            if (typeof session.connection.getSenders === 'function') {
                session.connection.getSenders().forEach(function(sender) {
                    if (sender && sender.track) {
                        try {
                            sender.track.stop();
                            log("Stopped sender track: " + sender.track.kind);
                        } catch (e) {
                            log("Error stopping sender track: " + e);
                        }
                    }
                });
            }
            if (typeof session.connection.getLocalStreams === 'function') {
                session.connection.getLocalStreams().forEach(function(stream) {
                    stopStreamTracks(stream);
                });
            }
        } catch (e) {
            log("Error during connection media cleanup: " + e);
        }
    }
    if (session._localMediaStream) {
        stopStreamTracks(session._localMediaStream);
    }
    if (Array.isArray(session._aipbxLocalStreams)) {
        session._aipbxLocalStreams.forEach(function(stream) {
            stopStreamTracks(stream);
        });
        session._aipbxLocalStreams = [];
    }
}

function cleanupMedia(session) {
    var s = session || currentSession;
    if (s) {
        if (s._mediaCleaned) {
            log("Media already cleaned for this session, skipping.");
            return;
        }
        s._mediaCleaned = true;
    }
    log("Cleaning up media streams and tracks...");
    stopSessionTracks(s);

    // Only clear shared DOM elements when tearing down the active session (or when none is active).
    if (!s || !currentSession || s === currentSession) {
        var remoteAudio = document.getElementById('remoteAudio');
        if (remoteAudio) {
            try {
                remoteAudio.pause();
                remoteAudio.srcObject = null;
            } catch (e) {}
        }
        clearVideo();
    }
    log("Media cleanup finished.");
}

var boundPeerConnections = typeof WeakSet === 'function' ? new WeakSet() : null;

function bindRemoteAudioTrack(track, stream, ownerSession) {
    if (ownerSession && currentSession && ownerSession !== currentSession && (!consult || ownerSession !== consult.leg)) {
        return;
    }
    var remoteAudio = document.getElementById('remoteAudio');
    if (!remoteAudio || !track) return;
    var current = remoteAudio.srcObject;
    if (current && current.getAudioTracks) {
        var existingTracks = current.getAudioTracks();
        if (existingTracks.length === 1 && existingTracks[0] === track && track.readyState !== 'ended') {
            return;
        }
    }
    remoteAudio.srcObject = stream || new MediaStream([track]);
    remoteAudio.muted = false;
    remoteAudio.volume = 1.0;
    remoteAudio.play().then(function() {
        if (ownerSession && currentSession && ownerSession !== currentSession && (!consult || ownerSession !== consult.leg)) {
            return;
        }
        log("Remote audio playing successfully");
        bridgeCall("onRemoteAudioPlaying");
    }).catch(function(err) {
        log("Audio play error: " + err);
    });
}

function attachSessionAudio(session) {
    var pc = session && session.connection;
    if (!pc || typeof pc.getReceivers !== 'function') return;
    var tracks = [];
    pc.getReceivers().forEach(function(r) {
        if (r && r.track && r.track.kind === 'audio') tracks.push(r.track);
    });
    if (tracks.length > 0) {
        bindRemoteAudioTrack(tracks[0], new MediaStream(tracks), session);
    }
}

function attachPeerConnectionHandlers(pc, ownerSession) {
    if (!pc) return;
    if (boundPeerConnections) {
        if (boundPeerConnections.has(pc)) return;
        boundPeerConnections.add(pc);
    } else {
        if (pc._aipbxHandlersBound) return;
        pc._aipbxHandlersBound = true;
    }
    log("Attaching peerconnection handlers to RTCPeerConnection");
    capIceGathering(pc);

    pc.addEventListener('iceconnectionstatechange', function() {
        log("ICE Connection State: " + pc.iceConnectionState);
    });
    pc.addEventListener('connectionstatechange', function() {
        log("PeerConnection State: " + pc.connectionState);
    });
    var iceGatherT0 = Date.now();
    pc.addEventListener('icegatheringstatechange', function() {
        if (pc.iceGatheringState === 'gathering') {
            iceGatherT0 = Date.now();
        }
        var elapsed = ((Date.now() - iceGatherT0) / 1000).toFixed(2);
        log("ICE Gathering State: " + pc.iceGatheringState + " (" + elapsed + "s)");
    });
    pc.addEventListener('icecandidate', function(e) {
        if (e.candidate) {
            var candStr = e.candidate.candidate || "";
            var typeMatch = candStr.match(/\btyp\s+(\S+)/);
            var protoMatch = candStr.match(/^candidate:\S+\s+\d+\s+(\S+)/);
            var candType = e.candidate.type || (typeMatch ? typeMatch[1] : "unknown");
            var candProto = e.candidate.protocol || (protoMatch ? protoMatch[1].toLowerCase() : "unknown");
            log("Local ICE Candidate: type=" + candType + " proto=" + candProto);
        } else {
            log("Local ICE Candidate gathering finished");
        }
    });

    try {
        if (pc.getReceivers) {
            var receivers = pc.getReceivers();
            receivers.forEach(function(r) {
                if (r.track && r.track.kind === 'audio') {
                    log("Found existing remote audio track on receiver: " + r.track.id);
                    bindRemoteAudioTrack(r.track, null, ownerSession);
                }
            });
        }
    } catch (err) {
        log("Error checking existing receivers: " + err);
    }

    // Standard track event only: onaddstream was removed, attaching the stream twice made the audio stutter
    pc.addEventListener('track', function(event) {
        if (event.track.kind === 'video') {
            attachRemoteVideo(event.track, ownerSession);
            return;
        }
        log("Received remote audio track: " + event.track.kind + " (enabled=" + event.track.enabled + ", readyState=" + event.track.readyState + ")");
        var stream = (event.streams && event.streams[0]) ? event.streams[0] : null;
        bindRemoteAudioTrack(event.track, stream, ownerSession);
    });
}

// ---- Video calls ----
// video: {w, h, fps} from the app (server limits) or null for audio only.
var videoActive = false;
var cameraFacing = 'user';
var localCameraEnabled = true;

function videoConstraint(video) {
    if (!video) return false;
    return {
        facingMode: cameraFacing,
        width: { ideal: video.w, max: video.w },
        height: { ideal: video.h, max: video.h },
        frameRate: { ideal: video.fps, max: video.fps }
    };
}

// Microphone + camera for a video call. When the camera cannot be
// opened (none, busy, refused) the call goes on with audio only.
function videoCallStream(video) {
    return acquireMediaStream({ audio: true, video: videoConstraint(video) })
        .catch(function(err) {
            log("Camera unavailable, audio only: " + err);
            bridgeCall("onCameraUnavailable");
            return acquireMediaStream({ audio: true, video: false });
        });
}

function offerHasVideo(request) {
    var body = request ? String(request.body || '') : '';
    return /(^|\n)m=video [1-9]/.test(body);
}

function setVideoActive(active) {
    if (videoActive === active) return;
    videoActive = active;
    log("Video active: " + active);
    bridgeCall("onVideoActive", !!active);
}

function localVideoSender(session) {
    var s = session || currentSession;
    var pc = s && s.connection;
    if (!pc || !pc.getSenders) return null;
    var found = null;
    pc.getSenders().forEach(function(sender) { if (sender && sender.track && sender.track.kind === 'video') found = sender; });
    return found;
}

function updateLocalPreview() {
    var sender = localVideoSender();
    var el = document.getElementById('localVideo');
    if (!sender || !el) return;
    el.srcObject = new MediaStream([sender.track]);
    el.style.display = 'block';
    el.style.opacity = localCameraEnabled ? '1' : '0.25';
    el.className = cameraFacing === 'user' ? 'mirror' : '';
    el.play().catch(function() {});
    setVideoActive(true);
}

// A video track counts once pictures arrive (a declined video stream
// gives a track that never unmutes).
function attachRemoteVideo(track, ownerSession) {
    var show = function() {
        if (ownerSession && currentSession && ownerSession !== currentSession) return;
        var el = document.getElementById('remoteVideo');
        if (!el) return;
        el.srcObject = new MediaStream([track]);
        el.play().catch(function() {});
        setVideoActive(true);
    };
    if (track.muted) track.addEventListener('unmute', show, { once: true });
    else show();
}

function clearVideo() {
    ['remoteVideo', 'localVideo'].forEach(function(id) {
        var el = document.getElementById(id);
        if (el) { try { el.srcObject = null; } catch (e) {} }
    });
    var lv = document.getElementById('localVideo');
    if (lv) { lv.style.display = 'none'; lv.style.opacity = '1'; }
    cameraFacing = 'user';
    localCameraEnabled = true;
    cameraSwitching = false;
    setVideoActive(false);
}

// Camera off/on: sync both JsSIP's _videoMuted flag and the live sender track so
// hold->resume or ICE restart (renegotiate -> _setLocalMediaStatus) never silently
// turns the user's camera back on.
function toggleCamera(enabled) {
    var on = !!enabled;
    localCameraEnabled = on;
    if (currentSession) {
        try {
            if (on && typeof currentSession.unmute === 'function') {
                currentSession.unmute({ audio: false, video: true });
            } else if (!on && typeof currentSession.mute === 'function') {
                currentSession.mute({ audio: false, video: true });
            }
        } catch (e) {}
    }
    var sender = localVideoSender();
    if (sender && sender.track) {
        var holdState = (currentSession && typeof currentSession.isOnHold === 'function') ? currentSession.isOnHold() : null;
        var held = !!(holdState && (holdState.local || holdState.remote));
        sender.track.enabled = on && !held;
    }
    var el = document.getElementById('localVideo');
    if (el) el.style.opacity = on ? '1' : '0.25';
}

// Front <-> back camera: a new track replaces the old one in place.
function switchCamera() {
    if (cameraSwitching) return;
    var session = currentSession;
    var sender = localVideoSender(session);
    if (!session || !sender || !sender.track) return;
    var old = sender.track;
    var next = cameraFacing === 'user' ? 'environment' : 'user';
    var settings = old.getSettings ? old.getSettings() : {};
    cameraSwitching = true;

    acquireMediaStream({ video: {
        facingMode: { exact: next },
        width: settings.width ? { ideal: settings.width } : undefined,
        height: settings.height ? { ideal: settings.height } : undefined,
        frameRate: settings.frameRate ? { ideal: settings.frameRate } : undefined
    } }, 8000).then(function(stream) {
        var tracks = stream.getVideoTracks ? stream.getVideoTracks() : [];
        var track = tracks[0];
        if (!track || session !== currentSession || (session.isEnded && session.isEnded())) {
            stopStreamTracks(stream);
            return;
        }
        track.enabled = localCameraEnabled && old.enabled;
        return sender.replaceTrack(track).then(function() {
            if (session !== currentSession || (session.isEnded && session.isEnded())) {
                stopStreamTracks(stream);
                return;
            }
            try { old.stop(); } catch (e) {}
            trackSessionLocalStream(session, stream);
            cameraFacing = next;
            updateLocalPreview();
        }).catch(function(err) {
            stopStreamTracks(stream);
            throw err;
        });
    }).catch(function(e) {
        log("switchCamera failed: " + e);
    }).then(function() {
        cameraSwitching = false;
    });
}

// Check whether a provisional SDP offers an active remote-to-local audio stream
// (port > 0, non-0.0.0.0 connection address, and direction sendrecv or sendonly;
// ignore rejected port-0, RFC 2543 0.0.0.0 hold, inactive, or recvonly).
function hasActiveRemoteAudioSdp(sdp) {
    if (!sdp || typeof sdp !== 'string') return false;
    var lines = sdp.split(/\r?\n/);
    var sessionDirection = 'sendrecv';
    var sessionZeroAddr = false;
    var inAudio = false;
    var audioActive = false;
    var audioDirection = null;
    var audioZeroAddr = null;

    function sectionIsActive() {
        if (!inAudio || !audioActive) return false;
        var isZero = audioZeroAddr !== null ? audioZeroAddr : sessionZeroAddr;
        if (isZero) return false;
        var dir = audioDirection || sessionDirection;
        return dir === 'sendrecv' || dir === 'sendonly';
    }

    for (var i = 0; i < lines.length; i++) {
        var line = lines[i].trim();
        if (line.indexOf('m=') === 0) {
            if (sectionIsActive()) return true;
            inAudio = false;
            audioActive = false;
            audioDirection = null;
            audioZeroAddr = null;
            var m = /^m=audio\s+(\d+)\b/i.exec(line);
            if (m) {
                inAudio = true;
                audioActive = parseInt(m[1], 10) > 0;
            }
            continue;
        }
        if (line.indexOf('c=IN ') === 0) {
            var z = /\s(0\.0\.0\.0|::)(?:\/\d+)?$/.test(line);
            if (inAudio) audioZeroAddr = z;
            else sessionZeroAddr = z;
            continue;
        }
        if (line === 'a=sendrecv' || line === 'a=sendonly' || line === 'a=recvonly' || line === 'a=inactive') {
            var d = line.slice(2);
            if (inAudio) audioDirection = d;
            else sessionDirection = d;
        }
    }
    return sectionIsActive();
}

function startKeepaliveTimer() {
    if (keepaliveTimer !== null) return;
    keepaliveTimer = setInterval(function() {
        try {
            if (authBlocked) return;
            if (ua && ua.isConnected && ua.isConnected()) {
                if (!ua.isRegistered || !ua.isRegistered()) {
                    log("Periodic Keepalive: ua connected but not registered, calling ua.register()");
                    ua.register();
                }
            }
        } catch (e) {}
    }, 30000);
}

function stopKeepaliveTimer() {
    if (keepaliveTimer !== null) {
        clearInterval(keepaliveTimer);
        keepaliveTimer = null;
    }
}

function initUA(wsUrl, sipUsername, password, domain, displayName, turnUrl, turnUser, turnPass) {
    try {
        if (window.JsSIP && JsSIP.debug && typeof JsSIP.debug.disable === 'function') {
            JsSIP.debug.disable();
        }

        var cleanWsUrl = String(wsUrl == null ? "" : wsUrl).trim();
        var cleanUser = sanitizeSipUser(sipUsername);
        var cleanDomain = sanitizeSipHost(domain);
        var cleanDisplay = sanitizeDisplayName(displayName) || cleanUser;

        if (!isValidWsUrl(cleanWsUrl) || !cleanUser || !cleanDomain) {
            log("initUA rejected invalid SIP endpoint parameters");
            bridgeCall("onStatusChanged", "DISCONNECTED");
            return;
        }

        var configKey = cleanWsUrl + "|" + cleanUser + "|" + cleanDomain;
        var credSig = credentialFingerprint(password, cleanDisplay);

        // Always apply fresh TURN/ICE settings so future calls & ICE restarts use rotated credentials.
        if (normalizeTurnUrls(turnUrl).length > 0 && turnUser && turnPass) {
            updateIceServers(turnUrl, turnUser, turnPass);
        } else {
            globalTurnExpiryMs = 0;
            globalIceServers = [{ urls: "stun:stun.l.google.com:19302" }];
        }

        var sameConfig = !!(ua && currentConfigKey === configKey);
        var sameCreds = (currentCredentialSig === credSig);

        // If credentials changed (e.g. rotated SIP password), clear auth block and update or recreate UA.
        if (!sameCreds) {
            authBlocked = false;
        }

        // If the UA already runs with the exact same settings & credentials, keep it alive.
        if (sameConfig && sameCreds) {
            if (ua.isConnected && ua.isConnected()) {
                if (ua.isRegistered && ua.isRegistered()) {
                    log("initUA: UA already connected and registered, keeping alive.");
                    bridgeCall("onStatusChanged", "CONNECTED");
                    return;
                } else if (!authBlocked) {
                    log("initUA: UA connected but not registered, re-registering...");
                    ua.register();
                    return;
                }
            } else if (uaState === "CONNECTING" && (Date.now() - uaConnectingSince) < 15000) {
                log("initUA: UA handshake already in progress, skipping duplicate start.");
                return;
            }
        }

        // A call in progress: stopping the UA would drop it.
        if (sameConfig && hasActiveCall()) {
            log("initUA: call in progress, keeping the UA");
            if (!sameCreds && typeof ua.set === 'function') {
                try {
                    ua.set('password', password);
                    ua.set('ha1', null);
                    ua.set('display_name', cleanDisplay);
                    currentCredentialSig = credSig;
                } catch (e) {}
            }
            var active = getActiveSessions();
            for (var i = 0; i < active.length; i++) markSessionPendingIceRestart(active[i]);
            try { if (!(ua.isConnected && ua.isConnected())) ua.start(); } catch (e) {}
            return;
        }

        currentConfigKey = configKey;
        currentCredentialSig = credSig;
        authBlocked = false;

        if (ua) {
            log("Stopping previous JsSIP UA...");
            var oldUa = ua;
            ua = null;
            try { oldUa.stop(); } catch (e) {}
        }

        log("Initializing JsSIP UA for " + cleanUser + " on " + cleanWsUrl);

        var socket = new JsSIP.WebSocketInterface(cleanWsUrl);

        var configuration = {
            sockets: [socket],
            uri: "sip:" + cleanUser + "@" + cleanDomain,
            authorization_user: cleanUser,
            password: password,
            display_name: cleanDisplay,
            register: true,
            register_expires: 300, // 5 min: keeps mobile NAT bindings fresh
            session_timers: true,
            session_timers_refresh_method: 'update',
            contact_uri: 'sip:' + cleanUser + '@192.0.2.1;transport=ws',
            connection_recovery_min_interval: 2,
            connection_recovery_max_interval: 15
        };

        var thisUa = new JsSIP.UA(configuration);
        ua = thisUa;
        uaState = "CONNECTING";
        uaConnectingSince = Date.now();
        startKeepaliveTimer();

        // JsSIP 3.1.x only emits 'registered' on the initial transition from
        // unregistered -> registered; subsequent 200 OK REGISTER refreshes
        // renew the timer silently. Observe REGISTER client transactions so
        // the native watchdog receives confirmation of every 2xx refresh.
        thisUa.on('newTransaction', function(e) {
            if (ua !== thisUa) return;
            var tx = e && e.transaction;
            if (!tx || !tx.request || tx.request.method !== 'REGISTER') return;
            if (!tx.eventHandlers || typeof tx.eventHandlers.onReceiveResponse !== 'function') return;
            var origOnReceive = tx.eventHandlers.onReceiveResponse;
            tx.eventHandlers.onReceiveResponse = function(response) {
                var wasRegistered = !!(thisUa.isRegistered && thisUa.isRegistered());
                var res = origOnReceive.apply(this, arguments);
                try {
                    if (ua === thisUa && wasRegistered && response && response.status_code >= 200 && response.status_code < 300) {
                        var exp = tx.request.getHeader ? tx.request.getHeader('expires') : null;
                        if (String(exp) !== '0' && thisUa.isRegistered && thisUa.isRegistered()) {
                            log("SIP REGISTER refresh confirmed");
                            bridgeCall("onStatusChanged", "CONNECTED");
                        }
                    }
                } catch (err) {}
                return res;
            };
        });

        thisUa.on('connecting', function() {
            if (ua !== thisUa) return;
            uaState = "CONNECTING";
            uaConnectingSince = Date.now();
            log("SIP connecting...");
            bridgeCall("onStatusChanged", "CONNECTING");
        });

        thisUa.on('connected', function() {
            if (ua !== thisUa) return;
            uaState = "CONNECTED";
            log("SIP WebSocket connected");
            if (pendingIceRestart && pendingIceRestart.length > 0) {
                iceRestartNow("SIP socket back after a network change");
            }
        });

        thisUa.on('registered', function() {
            if (ua !== thisUa) return;
            uaState = "CONNECTED";
            authBlocked = false;
            log("SIP registered successfully");
            bridgeCall("onStatusChanged", "CONNECTED");
        });

        thisUa.on('unregistered', function() {
            if (ua !== thisUa) return;
            log("SIP unregistered");
            bridgeCall("onStatusChanged", "DISCONNECTED");
        });

        thisUa.on('registrationFailed', function(e) {
            if (ua !== thisUa) return;
            var code = (e && e.response && e.response.status_code) ? Number(e.response.status_code) : 0;
            var cause = (e && e.cause) ? String(e.cause) : (code ? ("SIP " + code) : "Unknown");
            log("SIP registration failed: " + cause + (code ? " (" + code + ")" : ""));
            if (code === 401 || code === 403) {
                authBlocked = true;
                stopKeepaliveTimer();
                bridgeCall("onAuthFailed", code, cause);
            }
            bridgeCall("onStatusChanged", "DISCONNECTED");
        });

        thisUa.on('disconnected', function() {
            if (ua !== thisUa) return;
            uaState = "DISCONNECTED";
            log("SIP WebSocket disconnected");
            endStaleIncomingSession("SIP WebSocket disconnected");
            bridgeCall("onStatusChanged", "DISCONNECTED");
        });

        thisUa.on('newRTCSession', function(data) {
            if (ua !== thisUa) return;
            var session = data && data.session;
            if (!session) return;

            // Outgoing consultation transfer leg created by consultStart(): do not replace currentSession or reject as busy.
            if (consultCreating && session.direction === 'outgoing') {
                log("newRTCSession: consultation leg created");
                return;
            }

            if (currentSession && currentSession !== session) {
                if (typeof currentSession.isEnded === 'function' && !currentSession.isEnded()) {
                    if (session.direction === 'incoming') {
                        log("newRTCSession: Active call in progress, rejecting second incoming call with 486 Busy");
                        try {
                            session.terminate({
                                status_code: 486,
                                reason_phrase: "Busy Here"
                            });
                        } catch (e) {
                            log("Error rejecting second call with 486: " + e.message);
                        }
                    }
                    return;
                }
                log("newRTCSession: Cleaning up previous ended session");
                cleanupMedia(currentSession);
            }
            currentSession = session;
            bindSessionEvents(session);

            if (session.direction === 'incoming') {
                var ri = session.remote_identity || null;
                var rawNumber = (ri && ri.uri && ri.uri.user) ? String(ri.uri.user) : "";
                var rawName = (ri && ri.display_name) ? String(ri.display_name) : rawNumber;

                var callerNumber = rawNumber.replace(/-mob-webrtc$|-webrtc$|-sip$/, '');
                var callerName = (rawName === rawNumber) ? callerNumber : rawName.replace(/-mob-webrtc$|-webrtc$|-sip$/, '');

                log("Incoming call from " + maskTarget(callerNumber));

                bridgeCall("setIncomingVideo", offerHasVideo(data.request));
                bridgeCall("onIncomingCall", callerName, callerNumber);
            } else {
                log("newRTCSession for outgoing session");
            }
        });

        thisUa.start();

    } catch (err) {
        uaState = "DISCONNECTED";
        log("Error initUA: " + (err && err.message ? err.message : String(err)));
        bridgeCall("onStatusChanged", "DISCONNECTED");
    }
}

function bindSessionEvents(session) {
    if (!session || session._eventsBound) return;
    session._eventsBound = true;

    session.on('sending', function(e) {
        log("Sending SIP " + ((e && e.request && e.request.method) ? e.request.method : "INVITE"));
    });

    session.on('getusermediafailed', function(err) {
        log("JsSIP getusermediafailed: " + err);
    });

    session.on('peerconnection:createofferfailed', function(err) {
        log("JsSIP createofferfailed: " + err);
    });

    session.on('peerconnection:setlocaldescriptionfailed', function(err) {
        log("JsSIP setlocaldescriptionfailed: " + err);
    });

    session.on('peerconnection:createanswerfailed', function(err) {
        log("JsSIP createanswerfailed: " + err);
    });

    session.on('peerconnection:setremotedescriptionfailed', function(err) {
        log("JsSIP setremotedescriptionfailed: " + err);
    });

    session.on('hold', function() {
        if (currentSession !== session) return;
        bridgeCall("onHoldStateChanged", true);
    });

    session.on('unhold', function() {
        if (currentSession !== session) return;
        // Re-enforce local camera privacy mute if camera was disabled before hold.
        if (!localCameraEnabled) {
            var sender = localVideoSender(session);
            if (sender && sender.track) sender.track.enabled = false;
        }
        bridgeCall("onHoldStateChanged", false);
    });

    // Preserve progress notifications. Do not synthesize a second ringback over early media.
    var remoteOfferedMedia = false;
    var receivedRinging = false;
    session.on('progress', function(e) {
        if (currentSession !== session) return;
        log("Call progress: " + (e && e.originator ? e.originator : ""));
        if (e && e.originator === 'remote' && e.response) {
            if (e.response.status_code === 180) receivedRinging = true;
            if (hasActiveRemoteAudioSdp(e.response.body)) remoteOfferedMedia = true;
        }
        if (window.AndroidBridge && typeof window.AndroidBridge.onProgressWithRingback === 'function') {
            bridgeCall("onProgressWithRingback", receivedRinging && !remoteOfferedMedia);
        } else {
            bridgeCall("onCallProgress");
        }
        if (session.connection) attachPeerConnectionHandlers(session.connection, session);
    });

    session.on('confirmed', function() {
        if (currentSession !== session) return;
        log("Call confirmed/answered");
        if (isSessionPendingIceRestart(session)) iceRestartSession(session, "call confirmed after network change", 0);
        updateLocalPreview();
        bridgeCall("onCallConfirmed");
    });

    function onSessionFinished(label, cause) {
        // Check if this was the main caller leg of an active consultation transfer.
        if (consult && session === consult.main) {
            if (consultOnMainEnded(session)) return;
        }
        unmarkSessionPendingIceRestart(session);
        if (answeringSession === session) {
            answeringSession = null;
        }
        if (currentSession !== session) {
            stopSessionTracks(session);
            return;
        }
        clearTimeout(holdRetryTimer);
        holdRetryTimer = null;
        log("Call " + label + ": " + cause);
        cleanupMedia(session);
        currentSession = null;
        bridgeCall("onCallEnded", cause);
    }

    session.on('ended', function(e) {
        onSessionFinished("ended", session.aipbxEndCause || ((e && e.cause) ? String(e.cause) : "ENDED"));
    });

    session.on('failed', function(e) {
        onSessionFinished("failed", session.aipbxEndCause || ((e && e.cause) ? String(e.cause) : "FAILED"));
    });

    session.on('peerconnection', function(data) {
        if (data && data.peerconnection) {
            attachPeerConnectionHandlers(data.peerconnection, session);
        }
    });
}

/**
 * An incoming call that is still ringing belongs to the socket its INVITE came
 * on. When that socket closes, Asterisk can no longer reach it: its CANCEL (or
 * BYE) goes to the dead flow and a later answer over the new socket matches no
 * dialog. Left alone the session rings forever and "answering" it leaves the
 * call screen on ringing. End it locally so native code stops the ringing and
 * clears the incoming notification. An answered call is not touched: its media
 * survives a socket change (ICE restart logic above).
 */
function endStaleIncomingSession(reason) {
    var s = currentSession;
    if (!s || s.direction !== 'incoming') return;
    if (typeof s.isEnded === 'function' && s.isEnded()) return;
    if (typeof s.isEstablished === 'function' && s.isEstablished()) return;
    if (typeof s.isInProgress === 'function' && !s.isInProgress()) return;
    log("Ending unanswered incoming call: " + reason);
    answerToken++;
    if (answeringSession === s) answeringSession = null;
    s.aipbxEndCause = "TRANSPORT_LOST";
    try {
        // Fires 'failed' (cause Rejected locally): onSessionFinished cleans up
        // and reports TRANSPORT_LOST to native. Sending the 480 response fails
        // on the closed socket; that is expected and harmless.
        s.terminate({ status_code: 480, reason_phrase: 'Temporarily Unavailable' });
    } catch (e) {
        unmarkSessionPendingIceRestart(s);
        if (answeringSession === s) answeringSession = null;
        if (currentSession === s) {
            clearTimeout(holdRetryTimer);
            holdRetryTimer = null;
            cleanupMedia(s);
            currentSession = null;
            bridgeCall("onCallEnded", "TRANSPORT_LOST");
        }
    }
}

function makeCall(target, domain, turnUrl, turnUser, turnPass, video) {
    var callToken = ++outgoingCallToken;
    try {
        if (!ua) {
            log("makeCall error: UA not initialized");
            bridgeCall("onCallEnded", "NOT REGISTERED");
            return;
        }

        // Clean up any previous session or media BEFORE starting a new call; clear currentSession first
        // so the old session's ended callback cannot emit onCallEnded into the new outgoing call.
        if (consult) {
            consultClear();
        }
        if (currentSession) {
            log("makeCall: Cleaning up previous session before placing new call");
            var prevSession = currentSession;
            currentSession = null;
            try {
                if (typeof prevSession.isEnded === 'function' && !prevSession.isEnded()) {
                    prevSession.terminate();
                }
            } catch (e) {}
            cleanupMedia(prevSession);
        }

        var cleanTarget = sanitizeDialTarget(target, true);
        if (!cleanTarget) {
            log("makeCall error: Target is empty");
            bridgeCall("onCallEnded", "INVALID NUMBER");
            return;
        }

        var fallbackHost = (ua.configuration && ua.configuration.uri && ua.configuration.uri.host) ? ua.configuration.uri.host : "";
        var cleanHost = sanitizeSipHost(domain || fallbackHost);
        if (!cleanHost) {
            log("makeCall error: Invalid SIP domain");
            bridgeCall("onCallEnded", "INVALID DOMAIN");
            return;
        }

        var targetUri = "sip:" + cleanTarget + "@" + cleanHost;
        log("Placing call to " + maskTarget(cleanTarget));

        var iceServers;
        if (normalizeTurnUrls(turnUrl).length > 0 && turnUser && turnPass) {
            iceServers = updateIceServers(turnUrl, turnUser, turnPass);
        } else if (globalIceServers && globalIceServers.length > 0) {
            iceServers = globalIceServers.slice();
        } else {
            iceServers = [{ urls: "stun:stun.l.google.com:19302" }];
        }

        var pcHandlers = {
            peerconnection: function(e) {
                if (e && e.peerconnection) attachPeerConnectionHandlers(e.peerconnection, currentSession);
            }
        };

        var streamPromise = video
            ? videoCallStream(video)
            : acquireMediaStream({ audio: true, video: false });

        streamPromise.then(function(stream) {
            if (callToken !== outgoingCallToken || !ua) {
                log("makeCall aborted before ua.call (cancelled or re-initiated)");
                stopStreamTracks(stream);
                return;
            }
            placeCall(targetUri, {
                mediaStream: stream,
                pcConfig: { iceServers: iceServers },
                sessionTimersExpires: 120,
                eventHandlers: pcHandlers
            });
        }).catch(function(err) {
            if (callToken !== outgoingCallToken) return;
            log("makeCall: no media stream (" + ((err && err.name) ? (err.name + ": " + err.message) : String(err)) + ")");
            cleanupMedia();
            bridgeCall("onCallEnded", "NO_MEDIA");
        });
    } catch (err) {
        log("Exception in makeCall: " + (err && err.message ? err.message : String(err)));
        cleanupMedia();
        bridgeCall("onCallEnded", (err && err.message) ? err.message : "EXCEPTION");
    }
}

function placeCall(targetUri, options) {
    try {
        var sess = ua.call(targetUri, options);
        if (sess) {
            currentSession = sess;
            if (options && options.mediaStream) {
                trackSessionLocalStream(sess, options.mediaStream);
            }
            bindSessionEvents(sess);
            if (sess.connection) {
                attachPeerConnectionHandlers(sess.connection, sess);
            }
        } else {
            if (options && options.mediaStream) stopStreamTracks(options.mediaStream);
            log("makeCall: ua.call returned null");
            cleanupMedia();
            bridgeCall("onCallEnded", "CALL FAILED");
        }
    } catch (err) {
        if (options && options.mediaStream) stopStreamTracks(options.mediaStream);
        log("Exception in placeCall: " + (err && err.message ? err.message : String(err)));
        cleanupMedia();
        bridgeCall("onCallEnded", (err && err.message) ? err.message : "EXCEPTION");
    }
}

function answerCall(video) {
    if (!currentSession || currentSession.direction !== 'incoming') {
        log("answerCall error: No active incoming session");
        bridgeCall("onCallEnded", "NO_INCOMING_SESSION");
        return;
    }
    var session = currentSession;
    if ((session.isEnded && session.isEnded()) || (session.isEstablished && session.isEstablished()) || answeringSession === session) {
        log("answerCall ignored: session already answered, establishing, or ended");
        return;
    }
    answeringSession = session;
    var myAnswerToken = ++answerToken;

    var streamPromise = video
        ? videoCallStream(video)
        : acquireMediaStream({ audio: true, video: false });

    streamPromise.then(function(stream) {
        if (myAnswerToken !== answerToken || session !== currentSession || (session.isEnded && session.isEnded()) || (session.isEstablished && session.isEstablished())) {
            stopStreamTracks(stream);
            if (answeringSession === session) answeringSession = null;
            return;
        }
        answerWith(session, { mediaStream: stream, pcConfig: { iceServers: globalIceServers } });
    }).catch(function(err) {
        if (answeringSession === session) answeringSession = null;
        if (myAnswerToken !== answerToken || session !== currentSession) return;
        log("answerCall: no media stream (" + ((err && err.name) ? (err.name + ": " + err.message) : String(err)) + ")");
        cleanupMedia(session);
        bridgeCall("onCallEnded", "NO_MEDIA");
    });
}

function answerWith(session, answerOptions) {
    try {
        if (session && session === currentSession && session.direction === 'incoming' && !(session.isEnded && session.isEnded()) && !(session.isEstablished && session.isEstablished())) {
            log("Answering incoming call" + (answerOptions.mediaStream ? " with own stream" : ""));
            if (answerOptions && answerOptions.mediaStream) {
                trackSessionLocalStream(session, answerOptions.mediaStream);
            }
            session.answer(answerOptions);
            if (session.connection) {
                attachPeerConnectionHandlers(session.connection, session);
            }
        } else {
            if (answerOptions && answerOptions.mediaStream) stopStreamTracks(answerOptions.mediaStream);
            if (answeringSession === session) answeringSession = null;
            log("answerCall ignored: session state changed before answer()");
        }
    } catch (err) {
        if (answerOptions && answerOptions.mediaStream) stopStreamTracks(answerOptions.mediaStream);
        if (answeringSession === session) answeringSession = null;
        log("Exception in answerCall: " + (err && err.message ? err.message : String(err)));
        if (session === currentSession && !(session.isEstablished && session.isEstablished())) {
            cleanupMedia(session);
            currentSession = null;
            bridgeCall("onCallEnded", "ANSWER_FAILED: " + ((err && err.message) ? err.message : "EXCEPTION"));
        }
    }
}

function rejectCall() {
    answerToken++;
    answeringSession = null;
    log("Rejecting incoming call (SIP 603 Decline)");
    if (currentSession) {
        var sess = currentSession;
        if (sess.isEnded && sess.isEnded()) {
            cleanupMedia(sess);
            currentSession = null;
            return;
        }
        try {
            if (sess.direction === 'incoming' && !(sess.isEstablished && sess.isEstablished())) {
                sess.terminate({
                    status_code: 603,
                    reason_phrase: "Decline"
                });
            } else {
                sess.terminate();
            }
        } catch (e) {
            log("Exception rejecting call: " + (e && e.message ? e.message : String(e)));
            cleanupMedia(sess);
            if (currentSession === sess) currentSession = null;
            bridgeCall("onCallEnded", "REJECT_ERROR");
        }
    } else {
        cleanupMedia();
    }
}

function hangupCall() {
    outgoingCallToken++;
    answerToken++;
    answeringSession = null;
    clearTimeout(holdRetryTimer);
    holdRetryTimer = null;
    log("Terminating call");
    if (consult) {
        consultClear();
    }
    if (currentSession) {
        var sess = currentSession;
        if (sess.isEnded && sess.isEnded()) {
            cleanupMedia(sess);
            currentSession = null;
            return;
        }
        try {
            // Send 603 Decline ONLY for unanswered incoming calls; outgoing ringing calls send clean CANCEL.
            if (sess.direction === 'incoming' && !(sess.isEstablished && sess.isEstablished())) {
                sess.terminate({
                    status_code: 603,
                    reason_phrase: "Decline"
                });
            } else {
                sess.terminate();
            }
        } catch (e) {
            log("Exception terminating call: " + (e && e.message ? e.message : String(e)));
            cleanupMedia(sess);
            if (currentSession === sess) currentSession = null;
            bridgeCall("onCallEnded", "TERMINATE_ERROR");
        }
    } else {
        cleanupMedia();
    }
}

function transferCall(target, domain) {
    try {
        if (!currentSession || !(currentSession.isEstablished && currentSession.isEstablished())) {
            log("transferCall error: No established session");
            return false;
        }
        var cleanTarget = sanitizeDialTarget(target, false);
        if (!cleanTarget) {
            log("transferCall error: Invalid target number");
            return false;
        }
        var fallbackHost = (ua && ua.configuration && ua.configuration.uri && ua.configuration.uri.host) ? ua.configuration.uri.host : "";
        var cleanHost = sanitizeSipHost(domain || fallbackHost);
        if (!cleanHost) {
            log("transferCall error: Invalid SIP domain");
            return false;
        }
        var targetUri = "sip:" + cleanTarget + "@" + cleanHost;
        log("Transferring call to " + maskTarget(cleanTarget));
        if (typeof currentSession.refer !== 'function') {
            log("currentSession.refer is not available");
            return false;
        }
        // RFC 3515: REFER MUST include Contact header; JsSIP 3.1.2 omits it unless passed in extraHeaders.
        var contact = currentSession._contact || (ua && ua.contact ? ua.contact.toString() : "");
        var sub = currentSession.refer(targetUri, {
            extraHeaders: contact ? ["Contact: " + contact] : [],
            eventHandlers: {
                requestSucceeded: function() {
                    bridgeCall("onTransferState", "PENDING", cleanTarget);
                },
                requestFailed: function(e) {
                    var why = (e && e.response)
                        ? (e.response.status_code + (e.response.reason_phrase ? " " + e.response.reason_phrase : ""))
                        : ((e && e.cause) ? String(e.cause) : "REFER_FAILED");
                    log("SIP REFER rejected: " + why);
                    bridgeCall("onTransferState", "FAILED", why);
                },
                accepted: function() {
                    log("SIP REFER accepted (200 OK NOTIFY)");
                    bridgeCall("onTransferState", "ACCEPTED", cleanTarget);
                },
                failed: function(e) {
                    var line = e && e.status_line;
                    var why = line ? (line.status_code + (line.reason_phrase ? " " + line.reason_phrase : "")) : "NOTIFY_FAILED";
                    log("SIP REFER NOTIFY failed: " + why);
                    bridgeCall("onTransferState", "FAILED", why);
                }
            }
        });
        if (!sub) {
            log("SIP REFER returned falsy");
            return false;
        }
        log("SIP REFER triggered");
        return true;
    } catch (e) {
        log("Exception in transferCall: " + (e && e.message ? e.message : String(e)));
        return false;
    }
}

// ---- Attended / consultation transfer ----

function consultStart(target, domain) {
    var main = currentSession;
    if (!ua || !main || (main.isEnded && main.isEnded()) || !(main.isEstablished && main.isEstablished()) || consult || consultCreating) {
        log("consultStart rejected: invalid state");
        bridgeCall("onConsultStateChanged", "FAILED", "INVALID_STATE");
        return false;
    }
    var cleanTarget = sanitizeDialTarget(target, false);
    var fallbackHost = (ua.configuration && ua.configuration.uri && ua.configuration.uri.host) ? ua.configuration.uri.host : "";
    var cleanHost = sanitizeSipHost(domain || fallbackHost);
    if (!cleanTarget || !cleanHost) {
        log("consultStart rejected: invalid target or domain");
        bridgeCall("onConsultStateChanged", "FAILED", "INVALID_TARGET");
        return false;
    }

    var holdState = (typeof main.isOnHold === 'function') ? main.isOnHold() : { local: false };
    if (!holdState.local) {
        var held = false;
        try { held = main.hold({ useUpdate: true }) !== false; } catch (e) { held = false; }
        if (!held) {
            log("consultStart aborted: could not hold main call");
            bridgeCall("onConsultStateChanged", "FAILED", "HOLD_FAILED");
            return false;
        }
    }

    var myToken = ++consultToken;
    consult = {
        main: main,
        leg: null,
        target: cleanTarget,
        answered: false,
        completing: false,
        ringTimer: null,
        completeTimer: null,
        token: myToken
    };
    bridgeCall("onConsultStateChanged", "RINGING", cleanTarget);

    acquireMediaStream({ audio: true, video: false }).then(function(stream) {
        if (!consult || consult.token !== myToken || !ua || (main.isEnded && main.isEnded())) {
            stopStreamTracks(stream);
            return;
        }
        var targetUri = "sip:" + cleanTarget + "@" + cleanHost;
        var leg = null;
        var opts = {
            mediaStream: stream,
            pcConfig: { iceServers: globalIceServers.slice() },
            sessionTimersExpires: 120,
            eventHandlers: {
                peerconnection: function(e) {
                    if (e && e.peerconnection) attachPeerConnectionHandlers(e.peerconnection, leg);
                },
                confirmed: function() {
                    if (!consult || consult.token !== myToken) return;
                    clearTimeout(consult.ringTimer);
                    consult.ringTimer = null;
                    consult.answered = true;
                    bridgeCall("onConsultStateChanged", "TALKING", cleanTarget);
                },
                failed: function() {
                    if (leg) {
                        unmarkSessionPendingIceRestart(leg);
                        stopSessionTracks(leg);
                    }
                    if (!consult || consult.token !== myToken || consult.completing) return;
                    consultResumeMain("CONSULT_FAILED");
                },
                ended: function() {
                    if (leg) {
                        unmarkSessionPendingIceRestart(leg);
                        stopSessionTracks(leg);
                    }
                    if (!consult || consult.token !== myToken || consult.completing) return;
                    consultResumeMain("CONSULT_ENDED");
                }
            }
        };

        try {
            consultCreating = true;
            leg = ua.call(targetUri, opts);
        } catch (err) {
            stopStreamTracks(stream);
            log("consultStart ua.call error: " + err);
            consultResumeMain("CONSULT_ERROR");
            return;
        } finally {
            consultCreating = false;
        }

        if (!leg) {
            stopStreamTracks(stream);
            consultResumeMain("CONSULT_FAILED");
            return;
        }
        trackSessionLocalStream(leg, stream);
        consult.leg = leg;
        if (leg.connection) attachPeerConnectionHandlers(leg.connection, leg);

        consult.ringTimer = setTimeout(function() {
            if (consult && consult.token === myToken && !consult.answered && consult.leg && !(consult.leg.isEnded && consult.leg.isEnded())) {
                try { consult.leg.terminate(); } catch (e) {}
            }
        }, CONSULT_RING_TIMEOUT_MS);
    }).catch(function(err) {
        log("consultStart media error: " + err);
        if (consult && consult.token === myToken) {
            consultResumeMain("NO_MEDIA");
        }
    });
    return true;
}

function consultComplete() {
    if (!consult || !consult.answered || consult.completing) return false;
    var main = consult.main;
    var leg = consult.leg;
    var dialog = leg && leg._dialog && leg._dialog.id;
    if (!main || (main.isEnded && main.isEnded()) || !dialog || !leg.remote_identity || !leg.remote_identity.uri) {
        bridgeCall("onConsultStateChanged", "FAILED", "NO_DIALOG");
        return false;
    }
    consult.completing = true;
    var myToken = consult.token;
    var replaces = {
        request: { call_id: dialog.call_id },
        to_tag: dialog.remote_tag,
        from_tag: dialog.local_tag
    };
    var contact = main._contact || (ua && ua.contact ? ua.contact.toString() : "");

    function fail(why) {
        if (!consult || consult.token !== myToken) return;
        clearTimeout(consult.completeTimer);
        consult.completeTimer = null;
        consult.completing = false;
        bridgeCall("onConsultStateChanged", "COMPLETE_FAILED", why || "REFER_FAILED");
    }

    consult.completeTimer = setTimeout(function() {
        if (consult && consult.token === myToken && consult.completing) {
            fail("timeout");
        }
    }, CONSULT_COMPLETE_TIMEOUT_MS);

    try {
        var sub = main.refer(leg.remote_identity.uri.toString(), {
            replaces: replaces,
            extraHeaders: contact ? ["Contact: " + contact] : [],
            eventHandlers: {
                requestFailed: function(e) {
                    var why = (e && e.response) ? (e.response.status_code + " " + (e.response.reason_phrase || "")) : (e && e.cause || "REFER_FAILED");
                    fail(why);
                },
                failed: function(e) {
                    var why = (e && e.status_line) ? (e.status_line.status_code + " " + (e.status_line.reason_phrase || "")) : "NOTIFY_FAILED";
                    fail(why);
                },
                accepted: function() {
                    if (consult && consult.token === myToken) {
                        clearTimeout(consult.completeTimer);
                        consult.completeTimer = null;
                    }
                    bridgeCall("onConsultStateChanged", "COMPLETED", consult ? consult.target : "");
                    consultFinish();
                }
            }
        });
        if (!sub) {
            fail("REFER_REJECTED");
            return false;
        }
        return true;
    } catch (e) {
        fail(e && e.message ? e.message : "EXCEPTION");
        return false;
    }
}

function consultBack() {
    if (!consult) return;
    consult.completing = false;
    clearTimeout(consult.completeTimer);
    consult.completeTimer = null;
    var leg = consult.leg;
    if (leg && !(leg.isEnded && leg.isEnded())) {
        try { leg.terminate(); } catch (e) { consultResumeMain("CANCELLED"); }
    } else {
        consultResumeMain("CANCELLED");
    }
}

function consultCancel() {
    consultBack();
}

function consultResumeMain(reason) {
    if (!consult) return;
    var main = consult.main;
    var leg = consult.leg;
    clearTimeout(consult.ringTimer);
    clearTimeout(consult.completeTimer);
    consult = null;
    if (leg) {
        unmarkSessionPendingIceRestart(leg);
        stopSessionTracks(leg);
    }
    bridgeCall("onConsultStateChanged", "IDLE", reason || "");
    if (main && !(main.isEnded && main.isEnded())) {
        currentSession = main;
        attachSessionAudio(main);
        (function tryUnhold(attempt) {
            if (!main || (main.isEnded && main.isEnded()) || consult || currentSession !== main) return;
            if (attempt > 0 && typeof main.isOnHold === 'function' && !main.isOnHold().local) return;
            var ok = false;
            try { ok = main.unhold({ useUpdate: true }) !== false; } catch (e) {}
            if (!ok && attempt < 6) {
                setTimeout(function() { tryUnhold(attempt + 1); }, 250);
            }
        })(0);
    }
}

function consultFinish() {
    var c = consult;
    if (!c) return;
    clearTimeout(c.ringTimer);
    clearTimeout(c.completeTimer);
    consult = null;
    currentSession = null;
    [c.leg, c.main].forEach(function(sess) {
        if (!sess) return;
        unmarkSessionPendingIceRestart(sess);
        stopSessionTracks(sess);
        if (!(sess.isEnded && sess.isEnded())) {
            try { sess.terminate(); } catch (e) {}
        }
    });
    cleanupMedia();
    bridgeCall("onCallEnded", "TRANSFERRED");
}

function consultOnMainEnded(session) {
    if (!consult || session !== consult.main) return false;
    var leg = consult.leg;
    var completing = consult.completing;
    clearTimeout(consult.ringTimer);
    clearTimeout(consult.completeTimer);
    consult = null;
    unmarkSessionPendingIceRestart(session);
    stopSessionTracks(session);
    if (completing || !leg || (leg.isEnded && leg.isEnded())) {
        if (leg) {
            unmarkSessionPendingIceRestart(leg);
            stopSessionTracks(leg);
            if (!(leg.isEnded && leg.isEnded())) { try { leg.terminate(); } catch (e) {} }
        }
        currentSession = null;
        cleanupMedia();
        bridgeCall("onConsultStateChanged", "IDLE", completing ? "COMPLETED" : "ENDED");
        bridgeCall("onCallEnded", completing ? "TRANSFERRED" : "ENDED");
        return true;
    }
    // Promote consult leg to primary active call when original caller hangs up.
    currentSession = leg;
    bindSessionEvents(leg);
    attachSessionAudio(leg);
    bridgeCall("onConsultStateChanged", "PROMOTED", "");
    return true;
}

function consultClear() {
    if (!consult) return;
    clearTimeout(consult.ringTimer);
    clearTimeout(consult.completeTimer);
    var leg = consult.leg;
    consult = null;
    if (leg) {
        unmarkSessionPendingIceRestart(leg);
        stopSessionTracks(leg);
        if (!(leg.isEnded && leg.isEnded())) { try { leg.terminate(); } catch (e) {} }
    }
    bridgeCall("onConsultStateChanged", "IDLE", "CLEARED");
}

function sendDtmf(digit) {
    if (currentSession && typeof currentSession.sendDTMF === 'function') {
        log("Sending DTMF");
        try {
            currentSession.sendDTMF(String(digit == null ? "" : digit));
        } catch (e) {
            log("sendDTMF exception: " + (e && e.message ? e.message : String(e)));
        }
    }
}

function toggleMute(mute) {
    if (!currentSession) return false;
    var wantMuted = !!mute;
    try {
        if (currentSession.connection) {
            if (wantMuted && typeof currentSession.mute === 'function') {
                currentSession.mute({ audio: true });
            } else if (!wantMuted && typeof currentSession.unmute === 'function') {
                currentSession.unmute({ audio: true });
            }
            // Modern WebKit fallback where getLocalStreams() may be absent: sync sender tracks directly.
            if (typeof currentSession.connection.getSenders === 'function') {
                currentSession.connection.getSenders().forEach(function(sender) {
                    if (sender && sender.track && sender.track.kind === 'audio') {
                        sender.track.enabled = !wantMuted;
                    }
                });
            }
        }
        return true;
    } catch (e) {
        log("toggleMute exception: " + (e && e.message ? e.message : String(e)));
        return false;
    }
}

function toggleHold(hold) {
    if (!currentSession) return false;
    var session = currentSession;
    var wantHold = !!hold;
    clearTimeout(holdRetryTimer);
    holdRetryTimer = null;

    function attemptHold(tries) {
        if (currentSession !== session || (session.isEnded && session.isEnded())) return false;
        try {
            log(wantHold ? "Putting call on hold" : "Resuming call from hold");
            var ok = wantHold
                ? session.hold({ useUpdate: true })
                : session.unhold({ useUpdate: true });
            if (ok === false && tries < 4) {
                holdRetryTimer = setTimeout(function() {
                    holdRetryTimer = null;
                    attemptHold(tries + 1);
                }, 250);
                return false;
            }
            return ok !== false;
        } catch (e) {
            log("toggleHold exception: " + (e && e.message ? e.message : String(e)));
            return false;
        }
    }
    return attemptHold(0);
}

// force (native watchdog): REGISTER even when registered. A socket that died
// without an event still claims to be registered; the request then times out,
// registrationFailed reports DISCONNECTED and the app connects again.
function reRegister(force) {
    log("reRegister requested from native watchdog (force=" + !!force + ")");
    if (authBlocked && !force) {
        log("reRegister skipped: auth blocked (401/403); waiting for refreshed credentials");
        return;
    }
    if (ua) {
        try {
            if (ua.isConnected && ua.isConnected()) {
                if (force || !ua.isRegistered || !ua.isRegistered()) {
                    log("triggering ua.register()");
                    ua.register();
                } else {
                    log("ua is already registered and connected; keeping alive");
                }
            } else {
                // In JsSIP 3.1.2, ua.start() is a no-op if _status === STATUS_READY (2) while auto-recovery waits;
                // force reconnect via _transport.connect() when watchdog explicitly forces recovery.
                if (force && ua._transport && typeof ua._transport.connect === 'function') {
                    log("ua disconnected in recovery, triggering transport.connect()");
                    ua._transport.connect();
                } else {
                    log("ua is not connected, triggering ua.start()");
                    ua.start();
                }
            }
        } catch (e) {
            log("Error in reRegister(): " + (e && e.message ? e.message : String(e)));
        }
    } else {
        log("reRegister: ua is null");
    }
}

function checkEngineStatus() {
    var isReg = !!(ua && ua.isRegistered && ua.isRegistered());
    var isConn = !!(ua && ua.isConnected && ua.isConnected());
    log("checkEngineStatus: isRegistered=" + isReg + ", isConnected=" + isConn);
    bridgeCall("onStatusQueryResponse", isReg, isConn);
    return isReg;
}

function destroyUA() {
    outgoingCallToken++;
    answerToken++;
    answeringSession = null;
    stopKeepaliveTimer();
    clearIceRetryTimers();
    clearTimeout(holdRetryTimer);
    holdRetryTimer = null;
    pendingIceRestart = null;
    if (consult) {
        consultClear();
    }
    cleanupMedia();
    currentConfigKey = "";
    currentCredentialSig = "";
    globalIceServers = [];
    globalTurnExpiryMs = 0;
    authBlocked = false;
    uaState = "IDLE";
    currentSession = null;
    if (ua) {
        var oldUa = ua;
        ua = null;
        try { oldUa.stop(); } catch (e) {}
    }
}
