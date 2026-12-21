package dev.zcode.remote.terminal

import org.json.JSONObject

object WebViewTerminalScripts {
    const val PAUSE_FUNCTION = "window.__zcodePauseRemoteSockets()"
    const val RESUME_FUNCTION = "window.__zcodeResumeRemoteSockets()"
    const val SOCKETS_CLOSED_FUNCTION = "window.__zcodeRemoteSocketsClosed()"
    const val READY_FUNCTION = "window.__zcodeRemoteReadyForHandoff()"

    fun documentStart(deviceSid: String?, deviceMid: String?): String {
        val initialSid = jsNullableString(deviceSid)
        val initialMid = jsNullableString(deviceMid)
        return """
            (function () {
              if (window.__zcodeAndroidRemoteCoordinatorInstalled) { return; }
              window.__zcodeAndroidRemoteCoordinatorInstalled = true;
              var BRIDGE_NAME = '__ZcodeNative';
              var REMOTE_RELAY_PATH = '/api/v1/remote/ws2';
              var INITIAL_DEVICE_SID = $initialSid;
              var INITIAL_DEVICE_MID = $initialMid;
              var paused = false;
              var remoteSockets = [];
              var activeWorkspaceViewState = false;

              function parseUrl(input) {
                try {
                  if (typeof URL === 'function') {
                    return new URL(String(input), window.location.href);
                  }
                } catch (error) {}
                return null;
              }

              function isRemoteRelayUrl(input) {
                var url = parseUrl(input);
                if (!url) { return false; }
                if (url.protocol !== 'ws:' && url.protocol !== 'wss:') { return false; }
                return url.pathname === REMOTE_RELAY_PATH;
              }

              function trackSocket(socket) {
                remoteSockets.push(socket);
                var remove = function () {
                  var index = remoteSockets.indexOf(socket);
                  if (index !== -1) { remoteSockets.splice(index, 1); }
                };
                try { socket.addEventListener('close', remove); } catch (error) {}
                try {
                  socket.addEventListener('message', function (event) {
                    try {
                      if (typeof event.data !== 'string') { return; }
                      var message = JSON.parse(event.data);
                      if (!message || typeof message !== 'object') { return; }
                      if (message.type === 'auth_ack') {
                        var expectedSid = readUrlParam('sid') || INITIAL_DEVICE_SID;
                        var matchedDevice = typeof expectedSid === 'string' &&
                          expectedSid.length > 0 && message.device_sid === expectedSid;
                        socket.__zcodeAuthenticated = matchedDevice;
                        socket.__zcodePaired = matchedDevice && message.pair_status === 'matched';
                      } else if (message.type === 'pair_status_ack') {
                        if (socket.__zcodeAuthenticated === true) {
                          socket.__zcodePaired = message.pair_status === 'matched';
                        }
                      } else if (message.type === 'error' &&
                          (message.code === 'KICKED' || message.code === 'AUTH_FAILED' || message.code === 'WRONG_PARAM')) {
                        socket.__zcodeAuthenticated = false;
                        socket.__zcodePaired = false;
                      }
                    } catch (error) {}
                  });
                } catch (error) {}
              }

              function observeOutbound(data) {
                if (typeof data !== 'string' || data.length > 1048576) { return; }
                try {
                  var message = JSON.parse(data);
                  if (!message || message.type !== 'data' || !message.payload) { return; }
                  if (message.payload.zcode_type !== 'mobile-view-state-update') { return; }
                  var viewState = message.payload.viewState;
                  var key = viewState && typeof viewState.activeWorkspaceKey === 'string'
                    ? viewState.activeWorkspaceKey.trim()
                    : '';
                  activeWorkspaceViewState = key.length > 0;
                } catch (error) {}
              }

              function hasPairedRemoteSocket() {
                for (var index = 0; index < remoteSockets.length; index += 1) {
                  var socket = remoteSockets[index];
                  if (socket && socket.__zcodePaired === true &&
                      (socket.readyState === 0 || socket.readyState === 1)) {
                    return true;
                  }
                }
                return false;
              }

              function hasTerminalCredentials() {
                try {
                  var raw = window.localStorage.getItem('oauth:browser_session');
                  if (!raw) { return false; }
                  var session = JSON.parse(raw);
                  var jwt = session && session.zcodeJwtToken;
                  if (typeof jwt !== 'string' || !jwt.trim()) { return false; }
                } catch (error) {
                  return false;
                }
                var sid = readUrlParam('sid') || INITIAL_DEVICE_SID;
                return typeof sid === 'string' && sid.trim().length > 0;
              }

              var NativeWebSocket = window.WebSocket;
              if (typeof NativeWebSocket === 'function' &&
                  NativeWebSocket.prototype &&
                  !NativeWebSocket.prototype.__zcodeAndroidSendWrapped) {
                try {
                  var nativeSend = NativeWebSocket.prototype.send;
                  if (typeof nativeSend === 'function') {
                    NativeWebSocket.prototype.send = function (data) {
                      try {
                        if (this && this.__zcodePaired === true &&
                            remoteSockets.indexOf(this) !== -1) {
                          observeOutbound(data);
                        }
                      } catch (error) {}
                      return nativeSend.apply(this, arguments);
                    };
                    try { NativeWebSocket.prototype.__zcodeAndroidSendWrapped = true; } catch (error) {}
                  }
                } catch (error) {}
              }
              if (typeof NativeWebSocket === 'function' && !NativeWebSocket.__zcodeAndroidCoordinatorWrapped) {
                function ZcodeCoordinatedWebSocket(url, protocols) {
                  var remote = isRemoteRelayUrl(url);
                  if (remote && paused) {
                    throw new Error('zcode remote websocket paused');
                  }
                  var socket = protocols === undefined
                    ? new NativeWebSocket(url)
                    : new NativeWebSocket(url, protocols);
                  if (remote) { trackSocket(socket); }
                  return socket;
                }
                try { ZcodeCoordinatedWebSocket.prototype = NativeWebSocket.prototype; } catch (error) {}
                try {
                  ZcodeCoordinatedWebSocket.CONNECTING = NativeWebSocket.CONNECTING;
                  ZcodeCoordinatedWebSocket.OPEN = NativeWebSocket.OPEN;
                  ZcodeCoordinatedWebSocket.CLOSING = NativeWebSocket.CLOSING;
                  ZcodeCoordinatedWebSocket.CLOSED = NativeWebSocket.CLOSED;
                } catch (error) {}
                try { Object.setPrototypeOf(ZcodeCoordinatedWebSocket, NativeWebSocket); } catch (error) {}
                try { ZcodeCoordinatedWebSocket.__zcodeAndroidCoordinatorWrapped = true; } catch (error) {}
                try {
                  Object.defineProperty(window, 'WebSocket', {
                    configurable: true,
                    writable: true,
                    value: ZcodeCoordinatedWebSocket
                  });
                } catch (error) {
                  try { window.WebSocket = ZcodeCoordinatedWebSocket; } catch (inner) {}
                }
              }

              window.__zcodePauseRemoteSockets = function () {
                paused = true;
                for (var index = remoteSockets.length - 1; index >= 0; index -= 1) {
                  var socket = remoteSockets[index];
                  try {
                    if (socket.readyState === 0 || socket.readyState === 1) {
                      socket.close(1000, 'zcode-native-handoff');
                    }
                  } catch (error) {}
                }
                return true;
              };

              window.__zcodeResumeRemoteSockets = function () {
                paused = false;
                return true;
              };

              window.__zcodeRemoteSocketsClosed = function () {
                if (remoteSockets.length === 0) { return true; }
                for (var index = 0; index < remoteSockets.length; index += 1) {
                  var socket = remoteSockets[index];
                  if (!socket || socket.readyState !== 3) { return false; }
                }
                return true;
              };

              window.__zcodeRemoteReadyForHandoff = function () {
                return hasPairedRemoteSocket() && activeWorkspaceViewState && hasTerminalCredentials();
              };

              function readUrlParam(name) {
                try {
                  if (typeof URLSearchParams === 'function') {
                    var value = new URLSearchParams(window.location.search).get(name);
                    if (value) { return value; }
                  }
                } catch (error) {}
                return null;
              }

              function syncTerminalSession() {
                var bridge = window[BRIDGE_NAME];
                if (!bridge || typeof bridge.syncTerminalSession !== 'function') { return; }
                var sessionJson = null;
                try { sessionJson = window.localStorage.getItem('oauth:browser_session'); } catch (error) {}
                var origin = '';
                try { origin = window.location.origin; } catch (error) {}
                var sid = readUrlParam('sid') || INITIAL_DEVICE_SID;
                var mid = readUrlParam('mid') || INITIAL_DEVICE_MID;
                try { bridge.syncTerminalSession(sessionJson, origin, sid, mid); } catch (error) {}
              }

              window.addEventListener('zcode-browser-auth-change', syncTerminalSession);
              window.addEventListener('load', syncTerminalSession);
              try { document.addEventListener('DOMContentLoaded', syncTerminalSession); } catch (error) {}
              syncTerminalSession();
            })();
        """.trimIndent()
    }

    private fun jsNullableString(value: String?): String {
        val normalized = value?.trim()?.takeIf { it.isNotEmpty() } ?: return "null"
        return JSONObject.quote(normalized)
    }
}
