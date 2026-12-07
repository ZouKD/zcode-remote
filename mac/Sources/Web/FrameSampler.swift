import Foundation

/// 远程页 relay 帧采样：把页面收到的 WebSocket 消息解析成摘要写入本地文件，
/// 用来确认协议里「任务完成 / 等待确权 / 任务失败 / 断连」各是什么事件。
///
/// 页面收到的 relay 消息是 UTF-8 JSON 文本，type=data 的 payload 有两种形态：
/// - 话题帧 {topic, subscriptionId, logicalFrameId, kind:"complete"|"fragment", dataBase64}
/// - 传输帧 {zcode_type:"rpc-frame", messageSeq, fragmentIndex, fragmentCount, dataBase64}
/// 两者载荷都是 base64 → UTF-8 JSON；本采样只记结构摘要（文案逐级截断），不落全文。
///
/// 只在带 -ZCODE_FRAME_SAMPLE 启动参数时注入，日常使用零开销。
enum FrameSampler {
    static let handlerName = "zcodeFrameSample"

    static var isEnabled: Bool {
        ProcessInfo.processInfo.arguments.contains("-ZCODE_FRAME_SAMPLE")
    }

    static let source = """
        (function () {
          if (window.__zcFrameSampler) return 'already';
          window.__zcFrameSampler = true;
          var bridge = window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers['\(handlerName)'];
          if (!bridge || typeof bridge.postMessage !== 'function') return 'no-bridge';
          var OrigWS = window.WebSocket;
          if (!OrigWS) return 'no-ws';

          var MAX_SAMPLES = 20000;
          var FLUSH_EVERY = 30;
          var t0 = Date.now();
          var queue = [];
          var total = 0;
          var rpcAsm = {};

          function clip(v, n) {
            if (typeof v !== 'string') return v;
            return v.length > n ? v.slice(0, n) + '…' : v;
          }

          // 结构全保留、文案截断：能看到每个字段名，但会话正文不进磁盘
          function sanitize(v, depth) {
            if (depth > 6) return '<deep>';
            if (typeof v === 'string') return clip(v, 120);
            if (Array.isArray(v)) {
              var a = [];
              for (var i = 0; i < v.length && i < 64; i++) a.push(sanitize(v[i], depth + 1));
              if (v.length > 64) a.push('<+' + (v.length - 64) + '>');
              return a;
            }
            if (v && typeof v === 'object') {
              var o = {};
              var ks = Object.keys(v);
              for (var j = 0; j < ks.length && j < 24; j++) o[ks[j]] = sanitize(v[ks[j]], depth + 1);
              return o;
            }
            return v;
          }

          function flush() {
            if (!queue.length) return;
            var batch = queue;
            queue = [];
            try { bridge.postMessage(JSON.stringify(batch)); } catch (e) {}
          }
          setInterval(flush, 3000);

          function decodeBase64Utf8(b64) {
            var bin = atob(b64);
            var bytes = new Uint8Array(bin.length);
            for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
            return new TextDecoder().decode(bytes);
          }

          // vscode IPC 帧：tagged union + varint。帧 = [Array[type], payload]
          function varint(b, st) {
            var v = 0, shift = 0;
            for (;;) {
              var byte = b[st.i]; st.i += 1;
              v |= (byte & 0x7f) << shift;
              if (!(byte & 0x80)) return v;
              shift += 7;
            }
          }
          function readVal(b, st, depth) {
            if (depth > 4) return '<deep>';
            var tag = b[st.i]; st.i += 1;
            if (tag === 0) return undefined;
            if (tag === 1) { var n = varint(b, st); var s = new TextDecoder().decode(b.subarray(st.i, st.i + n)); st.i += n; return s; }
            if (tag === 2 || tag === 3) { var m = varint(b, st); st.i += m; return '<bin ' + m + '>'; }
            if (tag === 4) { var c = varint(b, st); var a = []; for (var j = 0; j < c; j++) a.push(readVal(b, st, depth + 1)); return a; }
            if (tag === 5) { var k = varint(b, st); var js = new TextDecoder().decode(b.subarray(st.i, st.i + k)); st.i += k; try { return JSON.parse(js); } catch (e) { return '<json?>'; } }
            if (tag === 6) return varint(b, st);
            return '<tag' + tag + '>';
          }
          function parseIpcFrame(bytes) {
            var st = { i: 0 };
            try {
              var head = readVal(bytes, st, 0);
              var body = readVal(bytes, st, 0);
              return { head: head, body: body };
            } catch (e) { return null; }
          }

          function push(rec) {
            queue.push(rec);
            total++;
            if (queue.length >= FLUSH_EVERY) flush();
            if (total >= MAX_SAMPLES) { flush(); window.WebSocket = OrigWS; }
          }

          // 载荷按结构摘要记录
          function recordPayload(obj, t, src) {
            var rec = { t: t, src: src };
            try {
              rec.body = sanitize(obj, 0);
            } catch (e) {
              rec.bodyError = String(e);
            }
            push(rec);
          }

          function onTopicFrame(o, t) {
            var rec = { t: t, src: 'topic', topic: o.topic, ord: o.logicalFrameOrdinal, kind: o.kind,
                        fid: o.logicalFrameId };
            if (o.dataBase64) {
              try {
                recordPayload(JSON.parse(decodeBase64Utf8(o.dataBase64)), t, 'topic-body|' + o.topic);
                return;
              } catch (e) { rec.bodyError = String(e); }
            }
            push(rec);
          }

          function onRpcFrame(o, t) {
            var key = o.messageSeq;
            var a = rpcAsm[key];
            if (!a) {
              if (Object.keys(rpcAsm).length > 200) rpcAsm = {};
              a = rpcAsm[key] = { n: o.fragmentCount, parts: new Array(o.fragmentCount), got: 0 };
            }
            if (a.parts[o.fragmentIndex] === undefined) { a.parts[o.fragmentIndex] = o.dataBase64; a.got++; }
            if (a.got < a.n) return;
            delete rpcAsm[key];
            var bin = atob(a.parts.join(''));
            var bytes = new Uint8Array(bin.length);
            for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
            // 先试 IPC 帧（0x04 开头），再退回纯 JSON
            if (bytes.length && bytes[0] === 4) {
              var f = parseIpcFrame(bytes);
              if (f) { recordPayload(f.body, t, 'rpc-ipc'); return; }
            }
            try {
              recordPayload(JSON.parse(new TextDecoder().decode(bytes)), t, 'rpc');
            } catch (e) {
              push({ t: t, src: 'rpc', decodeError: String(e), head: clip(new TextDecoder().decode(bytes), 80) });
            }
          }

          // 外层：{type:"data", payload:{...}} 或控制消息
          function handleRelay(txt, t) {
            var m;
            try { m = JSON.parse(txt); } catch (e) { return; }
            if (m.type !== 'data') {
              push({ t: t, src: 'ctl', type: m.type, code: m.code, pair: m.pair_status });
              return;
            }
            var p = m.payload;
            if (!p || typeof p !== 'object') return;
            if (p.zcode_type === 'rpc-frame') { onRpcFrame(p, t); return; }
            if (p.topic || p.subscriptionId) { onTopicFrame(p, t); return; }
            if (p.zcode_type) { recordPayload(p, t, 'relay|' + p.zcode_type); return; }
            push({ t: t, src: 'relay-other', keys: Object.keys(p).slice(0, 10) });
          }

          function onMessage(ev) {
            var txt;
            if (typeof ev.data === 'string') txt = ev.data;
            else if (ev.data instanceof ArrayBuffer) {
              try { txt = new TextDecoder().decode(ev.data); } catch (e) { return; }
            } else return;
            handleRelay(txt, Date.now() - t0);
          }

          function ZcSamplerWS(url, protocols) {
            var ws = protocols === undefined ? new OrigWS(url) : new OrigWS(url, protocols);
            ws.addEventListener('message', onMessage);
            return ws;
          }
          ZcSamplerWS.prototype = OrigWS.prototype;
          ZcSamplerWS.CONNECTING = OrigWS.CONNECTING;
          ZcSamplerWS.OPEN = OrigWS.OPEN;
          ZcSamplerWS.CLOSING = OrigWS.CLOSING;
          ZcSamplerWS.CLOSED = OrigWS.CLOSED;
          window.WebSocket = ZcSamplerWS;
          return 'ok';
        })();
        """

    /// 追加一批采样到 JSONL；失败静默（观测不影响主流程）。
    static func append(_ batch: String) {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("ZCodeRemote", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let file = dir.appendingPathComponent("frame-samples.jsonl")
        guard let data = (batch + "\n").data(using: .utf8) else { return }
        if let handle = try? FileHandle(forWritingTo: file) {
            handle.seekToEndOfFile()
            handle.write(data)
            try? handle.close()
        } else {
            try? data.write(to: file)
        }
    }
}
