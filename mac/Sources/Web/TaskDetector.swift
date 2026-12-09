import Foundation
import UserNotifications

/// 注入远程页（zcode.z.ai/remote）的脚本：任务结束检测 + 下拉刷新防误触探测 + 输入法回车防误发。
///
/// 任务状态判定：协议优先、流量兜底。
///
/// 协议判定（主路径）：页面收到的 relay 消息是 UTF-8 JSON，{type:"data"} 的
/// zcode_type="rpc-frame" 帧带 dataBase64，拼装后是 vscode IPC 帧（tag+varint），
/// 其帧体是话题帧 {topic:"conversation/<sessionId>", frame:{payload}}。会话流里
/// session.upserted 的 session.phase 取值 running/prewarming（执行中）、
/// completedSuccess/completedInterrupted（完成）、error（失败）；pendingInteraction(s)
/// 非空表示等待用户确权（permission）或输入（userInput）。判定口径与页面自身的
/// 通知逻辑一致，能区分完成、失败、中断、待确权、待输入。
///
/// 流量兜底（备份）：协议解不出（改版/非会话帧）时，按 WebSocket 字节流量
/// 「持续高位 → 回落且页面不可见」判结束。协议一旦生效，流量判定自动让位——
/// 等待确权时流量同样安静，流量判定会把「等确认」误报成「已完成」。
///
/// 断连：进入有任务后连接断开（3s 内无自动重连）仍按流量兜底上报中断。
/// 通知 payload：{outcome:"completed"|"failed"|"interrupted"|"needsPermission"|"needsInput", title?:"会话标题"}；
/// 旧流量通道的 {watchedMs:N} / {interrupted:true} 保持兼容（无 title）。
///
/// 下拉刷新探测段在 mac 上无消费者（无 UIRefreshControl 对应物，见 mac/CONTRACT.md ③），
/// 仅保留脚本本体与 zcodePullGate handler 兑现桥协议，native 侧收到后不做任何事。
///
/// 输入法回车防误发：WebKit 事件序 bug 165004——回车确认输入法组字时 compositionend
/// 先于 keydown 派发、且该 keydown 的 isComposing=false，页面「回车发送」无法把它与
/// 真正的发送回车区分，导致中文打字上屏时消息被打一半就发了出去。脚本吞掉组字收尾后
/// 极短窗口（50ms）内的 Enter keydown。mac 是重灾区（中文输入法 + WKWebView）。
///
/// 注意：iOS / Android（DetectorJs.kt）持有同一份脚本的同步副本，改一处要同步三处。
enum TaskDetector {
    static let messageHandlerName = "zcodeTaskDone"
    static let pullGateHandlerName = "zcodePullGate"

    static let source = """
        (function () {
          if (window.__zcTaskDetector) return 'already';
          window.__zcTaskDetector = true;
          var bridge = window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers['\(messageHandlerName)'];
          if (!bridge || typeof bridge.postMessage !== 'function') return 'no-bridge';
          var pullBridge = window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers['\(pullGateHandlerName)'];
          function notifyPullGate(blocked) {
            if (pullBridge) { try { pullBridge.postMessage(blocked ? 1 : 0); } catch (e) {} }
          }
          var OrigWS = window.WebSocket;
          if (!OrigWS) return 'no-ws';
          // 协议判定块是三端共享的同一份文本，平台差异只在这里：苹果端走 WKScriptMessageHandler
          function postTask(obj) {
            try { bridge.postMessage(JSON.stringify(obj)); } catch (e) {}
          }

        // —— relay 协议判定（与流量兜底互补）——
        var __zcProto = (function () {
          var TERMINAL = { completedSuccess: 'completed', completedInterrupted: 'interrupted', error: 'failed' };
          var sessions = {};
          var watched = {};
          var rpcAsm = {};
          var active = false;      // 一旦解出会话状态，流量兜底让位
          var stats = { msgs: 0, task: 0, sess: 0, topic: 0 };   // 本机调试计数：收到的消息数与三类状态事件数

          function b64Bytes(b64) {
            var bin = atob(b64);
            var bytes = new Uint8Array(bin.length);
            for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
            return bytes;
          }
          function decodeText(b64) {
            return new TextDecoder().decode(b64Bytes(b64));
          }
          function ipcVarint(b, st) {
            var v = 0, shift = 0;
            for (;;) {
              var byte = b[st.i]; st.i += 1;
              v |= (byte & 0x7f) << shift;
              if (!(byte & 0x80)) return v;
              shift += 7;
            }
          }
          function ipcRead(b, st, depth) {
            if (depth > 4 || st.i >= b.length) return undefined;
            var tag = b[st.i]; st.i += 1;
            if (tag === 0) return undefined;
            if (tag === 1) {
              var n = ipcVarint(b, st);
              var s = new TextDecoder().decode(b.subarray(st.i, st.i + n));
              st.i += n; return s;
            }
            if (tag === 2 || tag === 3) { var m = ipcVarint(b, st); st.i += m; return null; }
            if (tag === 4) {
              var c = ipcVarint(b, st), arr = [];
              for (var j = 0; j < c; j++) arr.push(ipcRead(b, st, depth + 1));
              return arr;
            }
            if (tag === 5) {
              var k = ipcVarint(b, st);
              var js = new TextDecoder().decode(b.subarray(st.i, st.i + k));
              st.i += k;
              try { return JSON.parse(js); } catch (e) { return null; }
            }
            if (tag === 6) return ipcVarint(b, st);
            return undefined;
          }
          function parseIpc(bytes) {
            var st = { i: 0 };
            try {
              ipcRead(bytes, st, 0);        // 帧头 [type, requestId]
              return ipcRead(bytes, st, 0); // 帧体
            } catch (e) { return null; }
          }

          // 确权类型归一：插件安装授权、工作区 hook 审核与普通授权一样需要用户放行
          function pendingKind(kind) {
            if (kind === 'userInput') return 'userInput';
            if (kind === 'permission' || kind === 'pluginInstall' || kind === 'workspaceHookReview') return 'permission';
            return null;
          }
          function pendingOf(s) {
            var pi = s.pendingInteraction;
            if (pi) { var pk = pendingKind(pi.kind); if (pk) return pk; }
            var arr = s.pendingInteractions;
            if (arr && arr.length) {
              var hasUI = false, hasPerm = false;
              for (var i = 0; i < arr.length; i++) {
                var it = arr[i] || {};
                var k = pendingKind(it.kind || (it.payload && it.payload.kind));
                if (k === 'userInput') hasUI = true;
                if (k === 'permission') hasPerm = true;
              }
              if (hasUI) return 'userInput';
              if (hasPerm) return 'permission';
            }
            var summ = s.pendingInteractionSummary;
            if (summ) {
              if (summ.userInputCount) return 'userInput';
              if (summ.permissionCount) return 'permission';
            }
            return null;
          }
          function stateOf(sid) {
            if (!sessions[sid]) sessions[sid] = { armed: false, pending: null, phase: null, title: null, updatedAt: 0, seq: 0 };
            return sessions[sid];
          }
          // 任务索引路径：确权可能随 task 一起下发（页面 UI 侧会把 session 的确权状态派生到 task 上）
          function taskPendingOf(t) {
            var pi = t.pendingInteraction || (t.meta && t.meta.pendingInteraction);
            if (pi) { var pk = pendingKind(pi.kind); if (pk) return pk; }
            var c = t.activity && t.activity.pendingInteractions;
            if (c) {
              if (c.userInputCount) return 'userInput';
              if (c.permissionCount) return 'permission';
            }
            return null;
          }
          // 会话视图快照：pendingInteractions 是数组，条目形如 {interactionId, payload:{kind}}
          function snapshotPendingOf(snap) {
            var arr = snap && snap.pendingInteractions;
            if (!arr || !arr.length) return null;
            var hasUI = false, hasPerm = false;
            for (var i = 0; i < arr.length; i++) {
              var it = arr[i] || {};
              var k = pendingKind(it.kind || (it.payload && it.payload.kind));
              if (k === 'userInput') hasUI = true;
              if (k === 'permission') hasPerm = true;
            }
            if (hasUI) return 'userInput';
            if (hasPerm) return 'permission';
            return null;
          }
          // 标题从会话状态缓存带出，供拿不到会话标识的上报路径（如无 sessionId 的 row）复用
          function emit(sid, ev) {
            active = true;
            // 用户正盯着页面就不打扰，与流量兜底口径一致
            if (!document.hidden) return;
            var st = sessions[sid];
            if (st && st.title) ev.title = st.title;
            postTask(ev);
          }
          function onSession(s) {
            if (!s || !s.sessionId) return;

            var pending = pendingOf(s);
            // 非当前会话也要处理确权：任务列表视图只推 sessions-index，没有 conversation 话题可置 watched
            if (!watched[s.sessionId] && !pending) return;
            var st = stateOf(s.sessionId);
            if (s.title) st.title = s.title;
            var phase = s.phase;
            if (pending !== st.pending) {
              if (pending) emit(s.sessionId, { outcome: pending === 'userInput' ? 'needsInput' : 'needsPermission' });
              st.pending = pending;
            }
            if (phase === 'running' || phase === 'prewarming') {
              st.armed = true;
            } else if (TERMINAL[phase]) {
              if (st.armed && !pending) emit(s.sessionId, { outcome: TERMINAL[phase] });
              st.armed = false;
            }
            st.phase = phase;
          }
          function firstWatched() {
            for (var k in watched) return k;
            return null;
          }
          // 任务列表索引（tasks-index）：task.liveStatus 是产品级状态
          // （idle/running/waiting/completed/error），页面停在任务列表时也能收到
          function onTask(t) {
            if (!t || !t.address || !t.address.taskId) return;
            var sid = t.address.taskId;
            var st = stateOf(sid);
            // 重连会重放旧帧：按 meta.updatedAt 丢弃比已见过更旧的事件
            var updatedAt = t.meta && t.meta.updatedAt;
            if (updatedAt && st.updatedAt && updatedAt < st.updatedAt) return;
            if (updatedAt) st.updatedAt = updatedAt;
            if (t.meta && t.meta.title) st.title = t.meta.title;
            var status = t.liveStatus;
            var phase = t.activity && t.activity.phase;
            var terminal = status === 'completed' || status === 'error';
            // 终态优先：完成/失败帧上残留的 pending 是过期信息，既不能据此发「需要授权」，
            // 也不能让它挡住完成上报（否则会漏报完成并反复重报等待）
            if (terminal) {
              st.pending = null;
              var outcome = status === 'error' ? 'failed'
                : (phase === 'completedInterrupted' ? 'interrupted' : 'completed');
              if (st.armed) emit(sid, { outcome: outcome });
              st.armed = false;
            } else {
              var pending = taskPendingOf(t);
              if (!pending && status === 'waiting') pending = 'permission';
              if (pending) {
                st.armed = true;
                if (st.pending !== pending) {
                  st.pending = pending;
                  emit(sid, { outcome: pending === 'userInput' ? 'needsInput' : 'needsPermission' });
                }
              } else if (st.pending) {
                st.pending = null;
              }
              if (status === 'running' || phase === 'running' || phase === 'prewarming') st.armed = true;
            }
            st.phase = status || phase;
          }
          // topicSid 来自外层话题帧：row 自身几乎不带 sessionId，靠它避免回退到「第一个打开的会话」
          function onRow(row, topicSid) {
            var kind = row && row.kind;
            if (kind !== 'permission' && kind !== 'userInput') return;
            var sid = row.sessionId || topicSid || firstWatched();
            if (!sid) return;
            var st = stateOf(sid);
            if (st.pending !== kind) {
              st.pending = kind;
              emit(sid, { outcome: kind === 'userInput' ? 'needsInput' : 'needsPermission' });
            }
          }
          function handleInner(o, sid) {
            if (!o || typeof o !== 'object') return;
            if (typeof o.topic === 'string' && o.topic.indexOf('conversation/') === 0) {
              var own = o.topic.slice(13);
              watched[own] = true;
              stateOf(own);
              stats.topic += 1;
              if (o.frame) handleInner(o.frame, own);
              if (o.payload) handleInner(o.payload, own);
              return;
            }
            if (o.kind === 'snapshot') {
              var snap = o.snapshot || {};
              // 会话视图快照：确权信号是 pendingInteractions 数组，标题在 meta.title
              if (typeof snap.sessionId === 'string') {
                var csid = snap.sessionId;
                watched[csid] = true;
                var cst = stateOf(csid);
                // 重订阅可能拿到比已处理增量更旧的快照：带 seq 时丢弃更旧的
                if (typeof snap.seq === 'number' && cst.seq && snap.seq < cst.seq) return;
                if (typeof snap.seq === 'number') cst.seq = snap.seq;
                // 快照只补空标题：晚到的旧快照不该覆盖增量已写入的标题
                if (!cst.title && snap.meta && snap.meta.title) cst.title = snap.meta.title;
                var cp = snapshotPendingOf(snap);
                // 空数组不当作「已解除」：旧快照会把新的 pending 误清，解除交给后续 upsert
                if (cp && cp !== cst.pending) {
                  cst.armed = true;
                  cst.pending = cp;
                  emit(csid, { outcome: cp === 'userInput' ? 'needsInput' : 'needsPermission' });
                }
                var cphase = snap.control && snap.control.phase;
                if (cphase === 'running' || cphase === 'prewarming') cst.armed = true;
              }
              // 任务索引快照：断连期间转入等待的任务，状态只出现在这里，与增量同等对待
              var tasks = snap.tasks || [];
              for (var k = 0; k < tasks.length; k++) {
                if (tasks[k] && tasks[k].liveStatus === 'waiting') onTask(tasks[k]);
              }
              var list = (snap.sessions) || [];
              for (var i = 0; i < list.length; i++) {
                var st = stateOf(list[i].sessionId);
                st.phase = list[i].phase;
                // 打开页面时任务已在跑：标题必须在此存下，否则首条通知没有会话标题
                if (list[i].title) st.title = list[i].title;
                // 会话索引快照同理：重连时已在等待，不报就永远报不出来
                var pending = pendingOf(list[i]);
                if (pending && pending !== st.pending) {
                  emit(list[i].sessionId, { outcome: pending === 'userInput' ? 'needsInput' : 'needsPermission' });
                }
                st.pending = pending;
                // 快照里正在跑的会话要置 armed：打开页面时任务在跑，结束后仍需提醒
                st.armed = list[i].phase === 'running' || list[i].phase === 'prewarming';
              }
              return;
            }
            if (o.kind === 'deltas') {
              var ds = o.deltas || [];
              for (var j = 0; j < ds.length; j++) {
                var d = ds[j];
                if (!d) continue;
                if (d.op === 'session.upserted') { stats.sess += 1; onSession(d.session); }
                else if (d.op === 'task.upserted' && d.task) { stats.task += 1; onTask(d.task); }
                else if ((d.op === 'row.appended' || d.op === 'row.upserted') && d.row) onRow(d.row, sid);
              }
              return;
            }
            // 非 conversation 话题也可能是嵌套信封（如 sessions-index 的 frame.payload），逐层下钻
            if (o.frame) handleInner(o.frame, sid);
            if (o.payload) handleInner(o.payload, sid);
          }
          function feed(data) {
            stats.msgs += 1;
            var txt;
            if (typeof data === 'string') txt = data;
            else if (data && data.byteLength !== undefined) {
              try { txt = new TextDecoder().decode(data); } catch (e) { return; }
            } else return;
            if (txt.length > 2 * 1024 * 1024) return;   // 大帧（附件等）与任务状态无关
            var m;
            try { m = JSON.parse(txt); } catch (e) { return; }
            if (m.type !== 'data' || !m.payload) return;
            var p = m.payload;
            if (p.zcode_type === 'rpc-frame') {
              var key = p.messageSeq, a = rpcAsm[key];
              if (!a) {
                if (Object.keys(rpcAsm).length > 200) rpcAsm = {};
                a = rpcAsm[key] = { n: p.fragmentCount, parts: new Array(p.fragmentCount), got: 0 };
              }
              if (a.parts[p.fragmentIndex] === undefined) {
                a.parts[p.fragmentIndex] = p.dataBase64;
                a.got++;
              }
              if (a.got < a.n) return;
              delete rpcAsm[key];
              try {
                var bytes = b64Bytes(a.parts.join(''));
                // 帧首字节 4 = IPC 帧（含控制消息，body 可能为空）；其他按纯 JSON 兜底
                if (bytes.length && bytes[0] === 4) {
                  var inner = parseIpc(bytes);
                  if (inner) { handleInner(inner); return; }
                }
                try { handleInner(JSON.parse(decodeText(a.parts.join('')))); } catch (e2) {}
              } catch (e3) {}
            }
            if (p.topic && p.dataBase64) {
              try { handleInner(JSON.parse(decodeText(p.dataBase64))); } catch (e) {}
            }
          }
          return {
            feed: feed,
            isActive: function () { return active; },
            // 只读快照：本机调试用，观察真实帧是否被解析
            inspect: function () {
              var out = { active: active, stats: stats, watched: [], sessions: {} };
              for (var k in watched) out.watched.push(k);
              for (var s in sessions) out.sessions[s] = { phase: sessions[s].phase, armed: sessions[s].armed, pending: sessions[s].pending, title: sessions[s].title };
              return out;
            }
          };
        })();
          // 调试入口：本机端到端验证用，不改变判定行为
          window.__zcTaskProto = __zcProto;

          // —— 阈值：每秒收包字节数判定 ——
          var TICK_MS = 1000;        // 统计窗口
          var HIGH_BYTES = 2048;     // 窗口内收到这么多字节视为「执行中」流量
          var ARM_MS = 15000;        // 高位需持续这么久才进入「有任务」状态（过滤翻历史等突发）
          var QUIET_MS = 6000;       // 「有任务」后需连续安静这么久才判定结束（过滤网络抖动）
          var GRACE_MS = 3000;       // 断连后等这么久排除页面自动重连，再定性为异常中断

          var bytesInWindow = 0;
          var highSince = 0;         // 本次连续高位起点，0 = 当前不是高位
          var armedAt = 0;           // 进入「有任务」状态的时刻
          var armed = false;
          var quietSince = 0;        // 回落后的安静起点
          var resolved = false;      // 本轮任务是否已出结果（已通知或用户在场看到）
          var openSockets = 0;
          var lastHighAt = 0;        // 最近一次高位窗口的时刻，断连时区分「执行中断」与「结束后断」
          var interruptTimer = 0;

          function sizeOf(data) {
            if (typeof data === 'string') return data.length;
            if (data && typeof data.size === 'number') return data.size;
            if (data && typeof data.byteLength === 'number') return data.byteLength;
            return 0;
          }

          function reset() {
            armed = false; resolved = false;
            highSince = 0; armedAt = 0; quietSince = 0;
            if (interruptTimer) { clearTimeout(interruptTimer); interruptTimer = 0; }
          }

          function onTick() {
            var now = Date.now();
            var high = bytesInWindow >= HIGH_BYTES && openSockets > 0;
            bytesInWindow = 0;
            if (high) {
              quietSince = 0;
              lastHighAt = now;
              if (!highSince) {
                highSince = now;
                if (resolved) { armed = false; resolved = false; } // 安静后流量再起 = 新一轮任务
              }
              if (!armed && now - highSince >= ARM_MS) {
                armed = true; armedAt = now; resolved = false;
              }
            } else {
              highSince = 0;
              if (armed && !resolved) {
                if (!quietSince) quietSince = now;
                if (now - quietSince >= QUIET_MS && openSockets > 0) {
                  resolved = true;
                  // 协议已能判定真实状态时，流量回落不再当作「结束」：
                  // 等待确权/输入时流量同样安静，流量判定会把「等确认」误报成「已完成」
                  if (__zcProto.isActive()) { reset(); return; }
                  // 页面不可见（用户没在盯）才提醒；否则视为用户亲眼看到结束
                  if (document.hidden) {
                    try {
                      bridge.postMessage(JSON.stringify({ watchedMs: now - armedAt }));
                      console.info('[zc-task-detector] task finished, notified');
                    } catch (e) { /* bridge 不可用即放弃 */ }
                  }
                }
              }
            }
          }

          function ZcWebSocket(url, protocols) {
            var ws = protocols === undefined ? new OrigWS(url) : new OrigWS(url, protocols);
            ws.addEventListener('open', function () {
              openSockets += 1;
              if (interruptTimer) { clearTimeout(interruptTimer); interruptTimer = 0; } // 自动重连成功，不算中断
            });
            ws.addEventListener('close', function () {
              openSockets = Math.max(0, openSockets - 1);
              if (openSockets > 0) return;
              if (armed && !resolved && !interruptTimer) {
                // 执行中连接断开：正常收尾不会有 close。等一小段排除自动重连，
                // 仍无连接则定性——最近还有高位流量=执行中断，安静已久=结束但没赶上判定
                interruptTimer = setTimeout(function () {
                  interruptTimer = 0;
                  if (!armed || resolved || openSockets > 0) return;
                  var interrupted = Date.now() - lastHighAt < QUIET_MS;
                  resolved = true;
                  if (__zcProto.isActive()) { reset(); return; }   // 协议通道自己会给出结论
                  if (document.hidden) {
                    try {
                      bridge.postMessage(JSON.stringify(
                        interrupted ? { interrupted: true } : { watchedMs: Date.now() - armedAt }));
                    } catch (e) { /* bridge 不可用即放弃 */ }
                  }
                  reset();
                }, GRACE_MS);
              } else {
                reset();
              }
            });
            ws.addEventListener('error', function () {});
            ws.addEventListener('message', function (ev) {
              bytesInWindow += sizeOf(ev.data);
              __zcProto.feed(ev.data);
            });
            return ws;
          }
          ZcWebSocket.prototype = OrigWS.prototype;
          ZcWebSocket.CONNECTING = OrigWS.CONNECTING;
          ZcWebSocket.OPEN = OrigWS.OPEN;
          ZcWebSocket.CLOSING = OrigWS.CLOSING;
          ZcWebSocket.CLOSED = OrigWS.CLOSED;
          window.WebSocket = ZcWebSocket;

          setInterval(onTick, TICK_MS);

          // —— 下拉刷新防误触探测（双端 BODY 同步块，勿单边改动）——
          // 触点命中「还能向上滚」的内层容器（overflowY 可滚且 scrollTop>0）时，
          // 本次手势是内容滚动而非下拉刷新，探测结果交给 native 决定是否放行。
          document.addEventListener('touchstart', function (e) {
            var t = e.touches[0];
            if (!t) return;
            var el = document.elementFromPoint(t.clientX, t.clientY);
            var blocked = false;
            for (var n = el; n && n.nodeType === 1; n = n.parentElement) {
              var oy = getComputedStyle(n).overflowY;
              if ((oy === 'auto' || oy === 'scroll' || oy === 'overlay') && n.scrollTop > 0) {
                blocked = true; break;
              }
            }
            notifyPullGate(blocked);
          }, { capture: true, passive: true });

          // —— 输入法回车防误发（三端 BODY 同步块，勿单边改动）——
          // WebKit(WKWebView/Safari) 事件序 bug 165004：回车确认输入法组字时
          // compositionend 先于 keydown 派发、且该 keydown 的 isComposing=false，
          // 页面的「回车发送」无法把它与真正的发送回车区分，打字上屏时消息被误发。
          // 对策：记录最近一次组字活动时刻，其后 IME_GRACE_MS 内的 Enter keydown 一律
          // 吞掉（preventDefault + stopImmediatePropagation；挂 window 捕获层，本脚本
          // 注入于 documentStart、先于页面脚本注册，必然最先收到）。真想发送的回车在
          // 时序上远离组字收尾，不受影响。Chromium(Android WebView) 本就把组字期 Enter
          // 标为 isComposing=true，本守卫对它是无害兜底。
          var IME_GRACE_MS = 50;
          var imeActiveAt = 0;
          ['compositionstart', 'compositionupdate', 'compositionend'].forEach(function (t) {
            window.addEventListener(t, function () { imeActiveAt = Date.now(); }, true);
          });
          window.addEventListener('keydown', function (e) {
            if (e.key !== 'Enter' && e.keyCode !== 13) return;
            if (e.isComposing || e.keyCode === 229 || Date.now() - imeActiveAt < IME_GRACE_MS) {
              e.preventDefault();
              e.stopImmediatePropagation();
            }
          }, true);

          return 'ok';
        })();
        """
}

/// 任务结束提醒的 native 侧（mac）：可见性判定、Dock 角标与本地通知。
/// UserNotifications 在 macOS 同样可用；红点数据走 InstanceStore.unreadDone（列表 UI 由界面模块消费）。
/// appActive 由 App 入口按 scenePhase 维护、回前台时调 syncBadge（iOS ZCodeRemoteApp.swift 同构，mac 归界面模块）。
/// 通道二（ntfy 推送）到达也走这里：PushListener 解析后调 handlePush，通知相关逻辑仍收敛在本类型。
@MainActor
enum TaskDone {
    /// 远程页面容器是否在窗口层级里（WebScreen 出现/消失维护）。
    static var pageVisible = false
    /// 当前处于窗口层级的远程页是哪个实例（与 pageVisible 同源维护）。
    /// 通道二推送到达时用于判断「用户是否正盯着这台电脑」——别对正在看的人弹提醒。
    static var visibleInstanceID: UUID?
    /// App 是否在前台（App 入口 scenePhase 维护）。
    static var appActive = true

    static var userWatching: Bool { pageVisible && appActive }

    static func requestAuthorization() {
        UNUserNotificationCenter.current()
            .requestAuthorization(options: [.alert, .badge]) { _, _ in }
    }

    /// 检测脚本上报：任务结束（interrupted=执行中连接断开，任务状态未知）。用户在场时视为亲眼看到，不打扰。
    static func handleFinished(instanceID: UUID, interrupted: Bool = false, outcome: String? = nil, sessionTitle: String? = nil) {
        // 端到端验证模式：绕过「在场不打扰」并跳过红点写入，只验证通知链路本身
        if TaskTestHarness.isEnabled {
            postNotification(instanceID: instanceID, interrupted: interrupted, outcome: outcome, sessionTitle: sessionTitle)
            return
        }
        guard !userWatching else { return }
        let store = InstanceStore.shared
        guard store.instance(instanceID) != nil else { return }
        store.markDone(instanceID)
        syncBadge()
        postNotification(instanceID: instanceID, interrupted: interrupted, outcome: outcome, sessionTitle: sessionTitle)
    }

    /// 通道二（ntfy 推送）到达。电脑端 hook 已带文案（标题=主机·项目、正文=摘要，失败带 ❌），直接
    /// 透传显示（Android Notifier 同构）。与 Android 的差异一处：用户正盯着这台电脑的页面时不重复
    /// 打扰——沿用通道一「在场视为亲眼看到」的策略；空文案兜底本地默认文案。
    static func handlePush(instanceID: UUID, title: String, body: String) {
        guard let instance = InstanceStore.shared.instance(instanceID) else { return }
        if userWatching, visibleInstanceID == instanceID { return }
        InstanceStore.shared.markDone(instanceID)
        syncBadge()
        let content = UNMutableNotificationContent()
        let t = title.trimmingCharacters(in: .whitespacesAndNewlines)
        let b = body.trimmingCharacters(in: .whitespacesAndNewlines)
        content.title = t.isEmpty ? "任务完成" : t
        content.body = b.isEmpty ? "「\(instance.name)」的任务执行完毕，打开查看" : b
        content.sound = .default
        // 与通道一共用实例 id 作标识：打开实例时一并撤下，两通道不会叠两条
        let request = UNNotificationRequest(identifier: instanceID.uuidString, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request)
    }

    /// 用户打开该实例：消化红点与提醒。
    static func clear(for instanceID: UUID) {
        InstanceStore.shared.clearDone(instanceID)
        let center = UNUserNotificationCenter.current()
        center.removePendingNotificationRequests(withIdentifiers: [instanceID.uuidString])
        center.removeDeliveredNotifications(withIdentifiers: [instanceID.uuidString])
        syncBadge()
    }

    /// Dock 图标角标 = 未读实例数（iOS 的桌面角标在 mac 上的对应物）。
    static func syncBadge() {
        UNUserNotificationCenter.current()
            .setBadgeCount(InstanceStore.shared.unreadDoneCount)
    }

    private static func postNotification(instanceID: UUID, interrupted: Bool, outcome: String?, sessionTitle: String? = nil) {
        guard let instance = InstanceStore.shared.instance(instanceID) else { return }
        let content = UNMutableNotificationContent()
        switch outcome {
        case "failed":
            content.title = "任务失败"
        case "needsPermission":
            content.title = "需要授权"
        case "needsInput":
            content.title = "等待回答"
        case "interrupted":
            content.title = "任务中断"
        default:
            content.title = interrupted ? "任务中断" : "任务完成"
        }
        // 有会话标题时正文改为「实例名」· 标题，便于区分并行任务；否则回退通用说明
        if let t = sessionTitle?.trimmingCharacters(in: .whitespacesAndNewlines), !t.isEmpty {
            content.body = "「\(instance.name)」· \(truncate(t))"
        } else {
            switch outcome {
            case "failed":
                content.body = "「\(instance.name)」的任务未能完成，点击查看详情"
            case "needsPermission":
                content.body = "「\(instance.name)」的任务需要授权才能继续，点击处理"
            case "needsInput":
                content.body = "「\(instance.name)」的任务在等你选择或补充信息，点击处理"
            case "interrupted":
                content.body = "「\(instance.name)」执行中与电脑的连接断开，任务状态请打开确认"
            default:
                if interrupted {
                    content.body = "「\(instance.name)」执行中与电脑的连接断开，任务状态请打开确认"
                } else {
                    content.body = "「\(instance.name)」的任务执行完毕，打开查看"
                }
            }
        }
        content.sound = .default
        let request = UNNotificationRequest(identifier: instanceID.uuidString, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request)
        // 端到端验证模式：把通知内容落盘，便于断言各状态文案
        if TaskTestHarness.isEnabled,
           let data = try? JSONSerialization.data(withJSONObject: ["title": content.title, "body": content.body]),
           let line = String(data: data, encoding: .utf8) {
            TaskTestHarness.append(file: "task-notif.jsonl", line: line)
        }
    }

    /// 会话标题超出上限时截断加省略号，避免通知栏二次截断出现双省略号
    static let sessionTitleMax = 24

    static func truncate(_ title: String, max: Int = sessionTitleMax) -> String {
        title.count <= max ? title : String(title.prefix(max)) + "…"
    }
}
