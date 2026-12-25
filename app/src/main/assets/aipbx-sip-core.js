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
var outgoingCallToken = 0;
var currentConfigKey = "";

// The network changed during a call: renew ICE once the SIP socket is back.
var pendingIceRestart = null;
var iceRetryTimer = null;

function log(msg) {
    if (window.AndroidBridge && window.AndroidBridge.log) {
        window.AndroidBridge.log(msg);
    }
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

function stopStreamTracks(stream) {
    if (!stream || typeof stream.getTracks !== 'function') return;
    stream.getTracks().forEach(function(t) {
        try { t.stop(); } catch (e) {}
    });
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

function hasActiveCall() {
    return !!(currentSession && !(currentSession.isEnded && currentSession.isEnded()));
}

// A new path for the call's audio: a re-INVITE with fresh ICE credentials, so the media
// moves to the new network (Wi-Fi <-> mobile) instead of staying on the dead one.
// JsSIP 3.1 sends the offer as soon as setLocalDescription resolves; on a restart the
// gathering state still reads "complete" from the old round, so the offer would leave
// without candidates and Asterisk answers without ICE ("Media Renegotiation Failed", the
// call drops). The local description is held until a relay candidate is in it or the new
// gathering is done (4 s at most). Same logic as webrtc_ice.js on the web.
function iceRestartNow(reason) {
    clearTimeout(iceRetryTimer);
    iceRetryTimer = null;
    var s = currentSession, pc = s && s.connection;
    if (!hasActiveCall() || pendingIceRestart !== s) {
        pendingIceRestart = null;
        return;
    }
    if (!pc || !(s.isEstablished && s.isEstablished()) || !ua || !ua.isConnected()) return;
    if (pc.__aipbxIceRestarting) return;
    pc.__aipbxIceRestarting = true;
    var orig = pc.setLocalDescription, sawGathering = false;
    function onState() { if (pc.iceGatheringState === "gathering") sawGathering = true; }
    pc.addEventListener("icegatheringstatechange", onState);
    function cleanup() {
        pc.removeEventListener("icegatheringstatechange", onState);
        pc.__aipbxIceRestarting = false;
    }
    function restore() {
        if (pc.setLocalDescription === setLocalDescription) pc.setLocalDescription = orig;
        cleanup();
    }
    function setLocalDescription() {
        pc.setLocalDescription = orig;
        var args = arguments;
        return Promise.resolve().then(function() { return orig.apply(pc, args); }).then(function() {
            return new Promise(function(resolve) {
                var t0 = Date.now();
                (function poll() {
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
    try {
        if (s.renegotiate({ rtcOfferConstraints: { iceRestart: true } })) {
            pendingIceRestart = null;
            log("ICE restart (" + reason + ")");
        } else {
            restore();
            iceRetryTimer = setTimeout(function() {
                iceRetryTimer = null;
                if (pendingIceRestart === s && currentSession === s) iceRestartNow(reason);
            }, 350);
        }
    } catch (e) {
        restore();
        log("ICE restart failed: " + e);
    }
}

// Called by the app when the default network changes.
function onNetworkChanged() {
    if (!hasActiveCall()) return;
    pendingIceRestart = currentSession;
    iceRestartNow("network changed");
}

// JsSIP 3.1 waits for ICE gathering to finish before it sends the SDP; an unreachable
// TURN address can hold that for seconds. Shortly after the first relay candidate (at
// most 3 s after the first candidate) gathering is ended with what there is.
function capIceGathering(pc) {
    if (pc.__aipbxIceCap) return;  // the handlers attach more than once per call
    pc.__aipbxIceCap = true;
    var done = false, timer = null;
    function finish() {
        if (done || pc.iceGatheringState === "complete") return;
        done = true;
        try { pc.dispatchEvent(new RTCPeerConnectionIceEvent("icecandidate", { candidate: null })); } catch (e) {}
    }
    pc.addEventListener("icegatheringstatechange", function() {
        if (pc.iceGatheringState === "gathering") { done = false; clearTimeout(timer); timer = null; }
    });
    pc.addEventListener("icecandidate", function(e) {
        if (!e.candidate || done) return;
        if (/ typ relay /.test(e.candidate.candidate || "")) {
            clearTimeout(timer); timer = setTimeout(finish, 300);
        } else if (!timer) {
            timer = setTimeout(finish, 3000);
        }
    });
}

window.onerror = function(msg, url, lineNo, columnNo, error) {
    log("JS Exception: " + msg + " at line " + lineNo + ":" + columnNo);
    return false;
};

function notifyEngineReady() {
    log("Phone engine HTML DOM ready. isSecureContext=" + window.isSecureContext + ", mediaDevices=" + (typeof navigator.mediaDevices));
    if (window.AndroidBridge && window.AndroidBridge.onEngineReady) {
        window.AndroidBridge.onEngineReady();
    }
}

if (document.readyState === 'complete' || document.readyState === 'interactive') {
    setTimeout(notifyEngineReady, 50);
} else {
    window.addEventListener('DOMContentLoaded', notifyEngineReady);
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
    if (s && s.connection) {
        try {
            if (s.connection.getSenders) {
                var senders = s.connection.getSenders();
                senders.forEach(function(sender) {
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
            if (s.connection.getLocalStreams) {
                var localStreams = s.connection.getLocalStreams();
                localStreams.forEach(function(stream) {
                    if (stream && stream.getTracks) {
                        stream.getTracks().forEach(function(track) {
                            try {
                                track.stop();
                                log("Stopped local stream track: " + track.kind);
                            } catch (e) {}
                        });
                    }
                });
            }
        } catch (e) {
            log("Error during connection media cleanup: " + e);
        }
    }
    var remoteAudio = document.getElementById('remoteAudio');
    if (remoteAudio) {
        try {
            remoteAudio.pause();
            remoteAudio.srcObject = null;
        } catch (e) {}
    }
    clearVideo();
    log("Media cleanup finished.");
}

var boundPeerConnections = typeof WeakSet === 'function' ? new WeakSet() : null;

function bindRemoteAudioTrack(track, stream) {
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
        log("Remote audio playing successfully");
        if (window.AndroidBridge && window.AndroidBridge.onRemoteAudioPlaying) {
            window.AndroidBridge.onRemoteAudioPlaying();
        }
    }).catch(function(err) {
        log("Audio play error: " + err);
    });
}

function attachPeerConnectionHandlers(pc) {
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
                    bindRemoteAudioTrack(r.track, null);
                }
            });
        }
    } catch (err) {
        log("Error checking existing receivers: " + err);
    }

    // Standard track event only: onaddstream was removed, attaching the stream twice made the audio stutter
    pc.addEventListener('track', function(event) {
        if (event.track.kind === 'video') {
            attachRemoteVideo(event.track);
            return;
        }
        log("Received remote audio track: " + event.track.kind + " (enabled=" + event.track.enabled + ", readyState=" + event.track.readyState + ")");
        var stream = (event.streams && event.streams[0]) ? event.streams[0] : null;
        bindRemoteAudioTrack(event.track, stream);
    });
}

// ---- Video calls ----
// video: {w, h, fps} from the app (server limits) or null for audio only.
var videoActive = false;
var cameraFacing = 'user';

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
            if (window.AndroidBridge && window.AndroidBridge.onCameraUnavailable) window.AndroidBridge.onCameraUnavailable();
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
    if (window.AndroidBridge && window.AndroidBridge.onVideoActive) window.AndroidBridge.onVideoActive(active);
}

function localVideoSender() {
    var pc = currentSession && currentSession.connection;
    if (!pc || !pc.getSenders) return null;
    var found = null;
    pc.getSenders().forEach(function(s) { if (s.track && s.track.kind === 'video') found = s; });
    return found;
}

function updateLocalPreview() {
    var sender = localVideoSender();
    var el = document.getElementById('localVideo');
    if (!sender || !el) return;
    el.srcObject = new MediaStream([sender.track]);
    el.style.display = 'block';
    el.className = cameraFacing === 'user' ? 'mirror' : '';
    el.play().catch(function() {});
    setVideoActive(true);
}

// A video track counts once pictures arrive (a declined video stream
// gives a track that never unmutes).
function attachRemoteVideo(track) {
    var show = function() {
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
    setVideoActive(false);
}

// Camera off/on: the stream stays, the other side sees black.
function toggleCamera(enabled) {
    var sender = localVideoSender();
    if (!sender) return;
    sender.track.enabled = !!enabled;
    var el = document.getElementById('localVideo');
    if (el) el.style.opacity = enabled ? '1' : '0.25';
}

// Front <-> back camera: a new track replaces the old one in place.
function switchCamera() {
    var sender = localVideoSender();
    if (!sender) return;
    var old = sender.track;
    var next = cameraFacing === 'user' ? 'environment' : 'user';
    var settings = old.getSettings ? old.getSettings() : {};
    navigator.mediaDevices.getUserMedia({ video: {
        facingMode: { exact: next },
        width: settings.width ? { ideal: settings.width } : undefined,
        height: settings.height ? { ideal: settings.height } : undefined,
        frameRate: settings.frameRate ? { ideal: settings.frameRate } : undefined
    } }).then(function(stream) {
        var track = stream.getVideoTracks()[0];
        track.enabled = old.enabled;
        return sender.replaceTrack(track).then(function() {
            old.stop();
            cameraFacing = next;
            updateLocalPreview();
        });
    }).catch(function(e) { log("switchCamera failed: " + e); });
}

function initUA(wsUrl, sipUsername, password, domain, displayName, turnUrl, turnUser, turnPass) {
    try {
        var normalizedTurnUrls = normalizeTurnUrls(turnUrl);
        var configKey = wsUrl + "|" + sipUsername + "|" + domain;

        // Future calls use the current ICE configuration even when the SIP UA is reused.
        globalIceServers = normalizedTurnUrls.length && turnUser && turnPass
            ? [{ urls: normalizedTurnUrls, username: turnUser, credential: turnPass }]
            : [{ urls: "stun:stun.l.google.com:19302" }];

        // If the UA already runs with the same settings and is connected, do not stop it for nothing.
        if (ua && currentConfigKey === configKey) {
            if (ua.isConnected && ua.isConnected()) {
                if (ua.isRegistered && ua.isRegistered()) {
                    log("initUA: UA already connected and registered for " + sipUsername + ", keeping alive.");
                    if (window.AndroidBridge) window.AndroidBridge.onStatusChanged("CONNECTED");
                    return;
                } else {
                    log("initUA: UA connected but not registered, re-registering...");
                    ua.register();
                    return;
                }
            }
        }

        // A call in progress: stopping the UA would end it. JsSIP reconnects the socket
        // by itself; the ICE restart follows once it is back.
        if (ua && currentConfigKey === configKey && hasActiveCall()) {
            log("initUA: call in progress, keeping the UA");
            pendingIceRestart = currentSession;
            try { if (!(ua.isConnected && ua.isConnected())) ua.start(); } catch (e) {}
            return;
        }

        currentConfigKey = configKey;

        if (ua) {
            log("Stopping previous JsSIP UA...");
            var oldUa = ua;
            ua = null;
            try { oldUa.stop(); } catch (e) {}
        }

        log("Initializing JsSIP UA for " + sipUsername + " on " + wsUrl);

        var socket = new JsSIP.WebSocketInterface(wsUrl);

        var configuration = {
            sockets: [socket],
            uri: "sip:" + sipUsername + "@" + domain,
            authorization_user: sipUsername,
            password: password,
            display_name: displayName || sipUsername,
            register: true,
            register_expires: 300, // 5 min: keeps mobile NAT bindings fresh
            session_timers: true,
            session_timers_refresh_method: 'update',
            contact_uri: 'sip:' + sipUsername + '@192.0.2.1;transport=ws',
            connection_recovery_min_interval: 2,
            connection_recovery_max_interval: 15
        };

        var thisUa = new JsSIP.UA(configuration);
        ua = thisUa;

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
                            log("SIP REGISTER refresh confirmed for " + sipUsername);
                            if (window.AndroidBridge) window.AndroidBridge.onStatusChanged("CONNECTED");
                        }
                    }
                } catch (err) {}
                return res;
            };
        });

        thisUa.on('connecting', function() {
            if (ua !== thisUa) return;
            log("SIP connecting to " + wsUrl + "...");
            if (window.AndroidBridge) window.AndroidBridge.onStatusChanged("CONNECTING");
        });

        thisUa.on('connected', function() {
            if (ua !== thisUa) return;
            log("SIP WebSocket connected");
            if (pendingIceRestart) iceRestartNow("SIP socket back after a network change");
        });

        thisUa.on('registered', function() {
            if (ua !== thisUa) return;
            log("SIP registered successfully as " + sipUsername);
            if (window.AndroidBridge) window.AndroidBridge.onStatusChanged("CONNECTED");
        });

        thisUa.on('unregistered', function() {
            if (ua !== thisUa) return;
            log("SIP unregistered");
            if (window.AndroidBridge) window.AndroidBridge.onStatusChanged("DISCONNECTED");
        });

        thisUa.on('registrationFailed', function(e) {
            if (ua !== thisUa) return;
            log("SIP registration failed: " + (e ? (e.cause || JSON.stringify(e)) : "Unknown"));
            if (window.AndroidBridge) window.AndroidBridge.onStatusChanged("DISCONNECTED");
        });

        thisUa.on('disconnected', function() {
            if (ua !== thisUa) return;
            log("SIP WebSocket disconnected");
            endStaleIncomingSession("SIP WebSocket disconnected");
            if (window.AndroidBridge) window.AndroidBridge.onStatusChanged("DISCONNECTED");
        });

        thisUa.on('newRTCSession', function(data) {
            if (ua !== thisUa) return;
            var session = data.session;
            if (currentSession && currentSession !== session) {
                // If there is already an active/ongoing call, reject the second incoming call with 486 Busy Here
                // instead of wiping media and muting the current active call.
                if (typeof currentSession.isEnded === 'function' && !currentSession.isEnded()) {
                    log("newRTCSession: Active call in progress, rejecting second call with 486 Busy");
                    try {
                        session.terminate({
                            status_code: 486,
                            reason_phrase: "Busy Here"
                        });
                    } catch (e) {
                        log("Error rejecting second call with 486: " + e.message);
                    }
                    return;
                }
                log("newRTCSession: Cleaning up previous session");
                cleanupMedia(currentSession);
            }
            currentSession = session;
            bindSessionEvents(session);

            if (session.direction === 'incoming') {
                var rawName = session.remote_identity.display_name || session.remote_identity.uri.user || "";
                var rawNumber = session.remote_identity.uri.user || "";

                var callerNumber = rawNumber.replace(/-mob-webrtc$|-webrtc$|-sip$/, '');
                var callerName = (rawName === rawNumber) ? callerNumber : rawName.replace(/-mob-webrtc$|-webrtc$|-sip$/, '');

                log("Incoming call from: " + callerName + " (" + callerNumber + ")");

                if (window.AndroidBridge) {
                    if (window.AndroidBridge.setIncomingVideo) window.AndroidBridge.setIncomingVideo(offerHasVideo(data.request));
                    window.AndroidBridge.onIncomingCall(callerName, callerNumber);
                }
            } else {
                log("newRTCSession for outgoing session");
            }
        });

        thisUa.start();

    } catch (err) {
        log("Error initUA: " + err.message);
        if (window.AndroidBridge) window.AndroidBridge.onStatusChanged("DISCONNECTED");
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

    // Check whether a provisional SDP offers an active remote-to-local audio stream
    // (port > 0 and direction sendrecv or sendonly; ignore rejected port-0, inactive, or recvonly).
    function hasActiveRemoteAudioSdp(sdp) {
        if (!sdp || typeof sdp !== 'string') return false;
        var lines = sdp.split(/\r?\n/);
        var sessionDirection = 'sendrecv';
        var inAudio = false;
        var audioActive = false;
        var audioDirection = null;
        for (var i = 0; i < lines.length; i++) {
            var line = lines[i].trim();
            if (line.indexOf('m=') === 0) {
                if (inAudio && audioActive) {
                    var dir = audioDirection || sessionDirection;
                    if (dir === 'sendrecv' || dir === 'sendonly') return true;
                }
                inAudio = false;
                audioActive = false;
                audioDirection = null;
                var m = /^m=audio\s+(\d+)\b/i.exec(line);
                if (m) {
                    inAudio = true;
                    audioActive = parseInt(m[1], 10) > 0;
                }
                continue;
            }
            if (line === 'a=sendrecv' || line === 'a=sendonly' || line === 'a=recvonly' || line === 'a=inactive') {
                var d = line.slice(2);
                if (inAudio) audioDirection = d;
                else sessionDirection = d;
            }
        }
        if (inAudio && audioActive) {
            var finalDir = audioDirection || sessionDirection;
            if (finalDir === 'sendrecv' || finalDir === 'sendonly') return true;
        }
        return false;
    }

    // Preserve progress notifications. Do not synthesize a second ringback over early media.
    var remoteOfferedMedia = false;
    var receivedRinging = false;
    session.on('progress', function(e) {
        log("Call progress: " + (e.originator || ""));
        if (e.originator === 'remote' && e.response) {
            if (e.response.status_code === 180) receivedRinging = true;
            if (hasActiveRemoteAudioSdp(e.response.body)) remoteOfferedMedia = true;
        }
        if (window.AndroidBridge) {
            if (window.AndroidBridge.onProgressWithRingback) {
                window.AndroidBridge.onProgressWithRingback(receivedRinging && !remoteOfferedMedia);
            } else {
                window.AndroidBridge.onCallProgress();
            }
        }
        if (session.connection) attachPeerConnectionHandlers(session.connection);
    });

    session.on('confirmed', function() {
        log("Call confirmed/answered");
        if (pendingIceRestart === session) iceRestartNow("call confirmed after network change");
        updateLocalPreview();
        if (window.AndroidBridge) window.AndroidBridge.onCallConfirmed();
    });

    session.on('ended', function(e) {
        log("Call ended: " + (e.cause || ""));
        cleanupMedia(session);
        if (pendingIceRestart === session) pendingIceRestart = null;
        currentSession = null;
        if (window.AndroidBridge) window.AndroidBridge.onCallEnded(e.cause || "ENDED");
    });

    session.on('failed', function(e) {
        log("Call failed: " + (e.cause || ""));
        cleanupMedia(session);
        if (pendingIceRestart === session) pendingIceRestart = null;
        if (currentSession === session) currentSession = null;
        if (window.AndroidBridge) window.AndroidBridge.onCallEnded(session.aipbxEndCause || e.cause || "FAILED");
    });

    session.on('peerconnection', function(data) {
        attachPeerConnectionHandlers(data.peerconnection);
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
    if (typeof s.isInProgress === 'function' && !s.isInProgress()) return;
    log("Ending unanswered incoming call: " + reason);
    s.aipbxEndCause = "TRANSPORT_LOST";
    try {
        // Fires 'failed' (cause Rejected locally): the handler cleans up and
        // reports TRANSPORT_LOST to native. Sending the response fails on the
        // closed socket; that is expected and harmless.
        s.terminate({ status_code: 480, reason_phrase: 'Temporarily Unavailable' });
    } catch (e) {
        cleanupMedia(s);
        if (currentSession === s) currentSession = null;
        if (window.AndroidBridge) window.AndroidBridge.onCallEnded("TRANSPORT_LOST");
    }
}

function makeCall(target, domain, turnUrl, turnUser, turnPass, video) {
    var callToken = ++outgoingCallToken;
    try {
        if (!ua) {
            log("makeCall error: UA not initialized");
            if (window.AndroidBridge) window.AndroidBridge.onCallEnded("NOT REGISTERED");
            return;
        }

        // Clean up any previous session or media left over before a new call
        if (currentSession) {
            log("makeCall: Cleaning up previous session before placing new call");
            try {
                if (typeof currentSession.isEnded === 'function' && !currentSession.isEnded()) {
                    currentSession.terminate();
                }
            } catch (e) {}
            cleanupMedia();
        }

        var rawTarget = (target || "").trim();
        var cleanTarget = /^cc[0-9]+$/.test(rawTarget) ? rawTarget : rawTarget.replace(/[^0-9*#+]/g, '');
        if (!cleanTarget) {
            log("makeCall error: Target is empty");
            if (window.AndroidBridge) window.AndroidBridge.onCallEnded("INVALID NUMBER");
            return;
        }

        var targetUri = "sip:" + cleanTarget + "@" + domain;
        log("Placing call to: " + targetUri);

        var iceServers = (globalIceServers && globalIceServers.length > 0) ? globalIceServers.slice() : [];
        var extraTurnUrls = normalizeTurnUrls(turnUrl);
        if (extraTurnUrls.length > 0 && turnUser && turnPass) {
            var exists = iceServers.some(function(s) {
                return JSON.stringify(normalizeTurnUrls(s.urls)) === JSON.stringify(extraTurnUrls);
            });
            if (!exists) {
                iceServers.unshift({
                    urls: extraTurnUrls,
                    username: turnUser,
                    credential: turnPass
                });
            }
        }
        // With TURN the public STUN server is NOT added.
        var hasTurn = iceServers.some(function(s) {
            var u = s.urls;
            if (!u) return false;
            if (typeof u === 'string') return u.indexOf("turn:") === 0 || u.indexOf("turns:") === 0;
            return u.some(function(x) { return x.indexOf("turn:") === 0 || x.indexOf("turns:") === 0; });
        });
        var hasStun = iceServers.some(function(s) { return s.urls && (typeof s.urls === 'string' ? s.urls.indexOf("stun:") !== -1 : s.urls.some(function(u) { return u.indexOf("stun:") !== -1; })); });
        if (!hasStun && !hasTurn) {
            iceServers.push({ urls: "stun:stun.l.google.com:19302" });
        }

        var pcHandlers = {
            peerconnection: function(e) {
                attachPeerConnectionHandlers(e.peerconnection);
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
            if (window.AndroidBridge) window.AndroidBridge.onCallEnded("NO_MEDIA");
        });
    } catch (err) {
        log("Exception in makeCall: " + err.message);
        cleanupMedia();
        if (window.AndroidBridge) window.AndroidBridge.onCallEnded(err.message || "EXCEPTION");
    }
}

function placeCall(targetUri, options) {
    try {
        currentSession = ua.call(targetUri, options);
        if (currentSession) {
            bindSessionEvents(currentSession);
            if (currentSession.connection) {
                attachPeerConnectionHandlers(currentSession.connection);
            }
        } else {
            log("makeCall: ua.call returned null");
            cleanupMedia();
            if (window.AndroidBridge) window.AndroidBridge.onCallEnded("CALL FAILED");
        }
    } catch (err) {
        log("Exception in placeCall: " + err.message);
        cleanupMedia();
        if (window.AndroidBridge) window.AndroidBridge.onCallEnded(err.message || "EXCEPTION");
    }
}

function answerCall(video) {
    if (!currentSession || currentSession.direction !== 'incoming') {
        log("answerCall error: No active incoming session");
        if (window.AndroidBridge) window.AndroidBridge.onCallEnded("NO_INCOMING_SESSION");
        return;
    }
    var session = currentSession;
    var streamPromise = video
        ? videoCallStream(video)
        : acquireMediaStream({ audio: true, video: false });

    streamPromise.then(function(stream) {
        if (session !== currentSession || session.isEnded()) {
            stopStreamTracks(stream);
            return;
        }
        answerWith({ mediaStream: stream, pcConfig: { iceServers: globalIceServers } });
    }).catch(function(err) {
        log("answerCall: no media stream (" + ((err && err.name) ? (err.name + ": " + err.message) : String(err)) + ")");
        cleanupMedia(session);
        if (window.AndroidBridge) window.AndroidBridge.onCallEnded("NO_MEDIA");
    });
}

function answerWith(answerOptions) {
    try {
        if (currentSession && currentSession.direction === 'incoming') {
            log("Answering incoming call" + (answerOptions.mediaStream ? " with own stream" : ""));
            currentSession.answer(answerOptions);
            if (currentSession.connection) {
                attachPeerConnectionHandlers(currentSession.connection);
            }
        } else {
            log("answerCall error: No active incoming session");
            if (window.AndroidBridge) window.AndroidBridge.onCallEnded("NO_INCOMING_SESSION");
        }
    } catch (err) {
        log("Exception in answerCall: " + err.message);
        cleanupMedia(currentSession);
        currentSession = null;
        if (window.AndroidBridge) window.AndroidBridge.onCallEnded("ANSWER_FAILED: " + (err.message || "EXCEPTION"));
    }
}

function rejectCall() {
    log("Rejecting incoming call (SIP 603 Decline)");
    if (currentSession) {
        var sess = currentSession;
        try {
            if (!sess.isEstablished()) {
                sess.terminate({
                    status_code: 603,
                    reason_phrase: "Decline"
                });
            } else {
                sess.terminate();
            }
        } catch (e) {
            log("Exception rejecting call: " + e.message);
            cleanupMedia(sess);
            if (currentSession === sess) currentSession = null;
            if (window.AndroidBridge) window.AndroidBridge.onCallEnded("REJECT_ERROR");
        }
    } else {
        cleanupMedia();
    }
}

function hangupCall() {
    outgoingCallToken++;
    log("Terminating call");
    if (currentSession) {
        var sess = currentSession;
        try {
            if (!sess.isEstablished()) {
                sess.terminate({
                    status_code: 603,
                    reason_phrase: "Decline"
                });
            } else {
                sess.terminate();
            }
        } catch (e) {
            log("Exception terminating call: " + e.message);
            cleanupMedia(sess);
            if (currentSession === sess) currentSession = null;
            if (window.AndroidBridge) window.AndroidBridge.onCallEnded("TERMINATE_ERROR");
        }
    } else {
        cleanupMedia();
    }
}

function transferCall(target, domain) {
    try {
        if (!currentSession) {
            log("transferCall error: No active session");
            return false;
        }
        var cleanTarget = (target || "").replace(/[^0-9*#+]/g, '');
        if (!cleanTarget) {
            log("transferCall error: Invalid target number");
            return false;
        }
        var targetHost = domain || (ua && ua.configuration && ua.configuration.uri ? ua.configuration.uri.host : "");
        var targetUri = targetHost ? ("sip:" + cleanTarget + "@" + targetHost) : ("sip:" + cleanTarget);
        log("Transferring call to: " + targetUri);
        if (typeof currentSession.refer === 'function') {
            currentSession.refer(targetUri);
            log("SIP REFER successfully triggered for " + targetUri);
            return true;
        } else {
            log("currentSession.refer is not available");
            return false;
        }
    } catch (e) {
        log("Exception in transferCall: " + e.message);
        return false;
    }
}

function sendDtmf(digit) {
    if (currentSession && typeof currentSession.sendDTMF === 'function') {
        log("Sending DTMF");
        try {
            currentSession.sendDTMF(digit);
        } catch (e) {
            log("sendDTMF exception: " + e.message);
        }
    }
}

function toggleMute(mute) {
    if (currentSession) {
        if (mute) {
            currentSession.mute({ audio: true });
        } else {
            currentSession.unmute({ audio: true });
        }
    }
}

function toggleHold(hold) {
    if (currentSession) {
        try {
            if (hold) {
                log("Putting call on hold");
                currentSession.hold({ useUpdate: true });
            } else {
                log("Resuming call from hold");
                currentSession.unhold({ useUpdate: true });
            }
        } catch (e) {
            log("toggleHold exception: " + e.message);
        }
    }
}

// force (native watchdog): REGISTER even when registered. A socket that died
// without an event still claims to be registered; the request then times out,
// registrationFailed reports DISCONNECTED and the app connects again.
function reRegister(force) {
    log("reRegister requested from native watchdog (force=" + !!force + ")");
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
                log("ua is not connected, triggering ua.start()");
                ua.start();
            }
        } catch (e) {
            log("Error in ua.register(): " + e.message);
        }
    } else {
        log("reRegister: ua is null");
    }
}

function checkEngineStatus() {
    var isReg = !!(ua && ua.isRegistered && ua.isRegistered());
    var isConn = !!(ua && ua.isConnected && ua.isConnected());
    log("checkEngineStatus: isRegistered=" + isReg + ", isConnected=" + isConn);
    if (window.AndroidBridge && window.AndroidBridge.onStatusQueryResponse) {
        window.AndroidBridge.onStatusQueryResponse(isReg, isConn);
    }
    return isReg;
}

// Mobile NAT keepalive every 30 seconds
setInterval(function() {
    try {
        if (ua && ua.isConnected && ua.isConnected()) {
            if (!ua.isRegistered || !ua.isRegistered()) {
                log("Periodic Keepalive: ua connected but not registered, calling ua.register()");
                ua.register();
            }
        }
    } catch (e) {}
}, 30000);

function destroyUA() {
    outgoingCallToken++;
    cleanupMedia();
    currentConfigKey = "";
    currentSession = null;
    if (ua) {
        var oldUa = ua;
        ua = null;
        try { oldUa.stop(); } catch (e) {}
    }
}
