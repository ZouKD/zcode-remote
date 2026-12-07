import Foundation

/// 注入检测的端到端验证器（仅 -ZCODE_TASK_TEST 启动参数开启）。
///
/// 往真实页面注入构造帧（完成/失败/待确权/中断），走真实链路验证：
/// 注入脚本 → `__zcTaskProto` 判定 → WKScriptMessageHandler → TaskDone 通知。
/// 页面不可见是通知的前提，这里直接覆写 `document.hidden` 模拟，不真去隐藏窗口。
///
/// 与 FrameSampler 一样属于调试工具：不参与产品行为，验证完可删。
enum TaskTestHarness {
    static let handlerName = "zcodeTaskTest"

    static var isEnabled: Bool {
        ProcessInfo.processInfo.arguments.contains("-ZCODE_TASK_TEST")
    }

    static let source = """
        (function () {
          if (window.__zcTaskTest) return 'already';
          window.__zcTaskTest = true;
          var bridge = window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers['\(handlerName)'];
          if (!bridge) return 'no-bridge';

          function post(o) { try { bridge.postMessage(JSON.stringify(o)); } catch (e) {} }

          // 通知只在页面不可见时发；覆写 getter 模拟「用户没在盯」
          try {
            Object.defineProperty(document, 'hidden', { get: function () { return true; }, configurable: true });
          } catch (e) { post({ step: 'hidden-patch-failed', err: String(e) }); }

          function varint(n) {
            var out = [];
            while (n >= 0x80) { out.push((n & 0x7f) | 0x80); n >>>= 7; }
            out.push(n);
            return out;
          }
          function b64(bytes) {
            var s = '';
            for (var i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
            return btoa(s);
          }
          // vscode IPC 帧：[Array[type, id], Object body]
          function ipcFrame(body) {
            var json = new TextEncoder().encode(JSON.stringify(body));
            var head = [4, 2, 6].concat(varint(3104751)).concat([6, 1, 5]).concat(varint(json.length));
            var out = new Uint8Array(head.length + json.length);
            out.set(head, 0);
            out.set(json, head.length);
            return out;
          }
          var seq = 0;
          function feed(sid, payload) {
            var proto = window.__zcTaskProto;
            if (!proto) { post({ step: 'no-proto' }); return false; }
            seq += 1;
            var body = {
              wireVersion: 3, kind: 'complete', topic: 'conversation/' + sid,
              frame: { topic: 'conversation/' + sid, subscriptionId: 'sub_test', sentAt: Date.now(), fromSeq: 1, toSeq: 2, payload: payload }
            };
            var bytes = ipcFrame(body);
            proto.feed(JSON.stringify({
              type: 'data',
              payload: {
                zcode_type: 'rpc-frame', bridgeSessionId: 'bridge-test',
                seq: seq, messageSeq: seq, fragmentIndex: 0, fragmentCount: 1,
                messageBytes: bytes.length, checksum: { algorithm: 'crc32', value: 0 },
                dataBase64: b64(bytes)
              }
            }));
            return true;
          }
          function upsert(sid, patch) {
            var s = { sessionId: sid, phase: 'running' };
            for (var k in patch) s[k] = patch[k];
            feed(sid, { kind: 'deltas', deltas: [{ op: 'session.upserted', session: s }] });
          }
          // 任务列表索引的真实形态（页面停在任务列表时唯一能收到的状态源）
          function taskUpsert(id, status, phase) {
            feed('conversation/' + id, { kind: 'deltas', deltas: [{ op: 'task.upserted', task: {
              address: { workspacePath: '/tmp/e2e', taskId: id },
              meta: { taskId: id, traceId: 'trace-' + id, title: 'e2e', workspacePath: '/tmp/e2e', createdAt: 1, updatedAt: Date.now(), mode: 'default' },
              membership: { pinned: false, archived: false, active: true },
              sourceAvailability: 'online',
              liveStatus: status,
              activity: { phase: phase || status, lastActivityAt: Date.now(), hasBackgroundWork: false }
            } }] });
          }

          function feedAll() {
            // 任务列表路径（liveStatus）
            taskUpsert('task_e2e_done', 'running');
            taskUpsert('task_e2e_done', 'completed');
            post({ step: 'fed-task-done' });

            taskUpsert('task_e2e_fail', 'running');
            taskUpsert('task_e2e_fail', 'error');
            post({ step: 'fed-task-fail' });

            // waiting → 恢复 → 完成：waiting 要提醒，且不能把等待误报成完成
            taskUpsert('task_e2e_wait', 'running');
            taskUpsert('task_e2e_wait', 'waiting');
            taskUpsert('task_e2e_wait', 'running');
            taskUpsert('task_e2e_wait', 'completed');
            post({ step: 'fed-task-wait' });

            // 中断完成由 activity.phase 表达
            taskUpsert('task_e2e_int', 'running');
            taskUpsert('task_e2e_int', 'completed', 'completedInterrupted');
            post({ step: 'fed-task-int' });

            // 会话视图路径（session.upserted + 确权行）
            upsert('sess_e2e_done', { phase: 'running' });
            upsert('sess_e2e_done', { phase: 'completedSuccess' });
            post({ step: 'fed-sess-done' });

            upsert('sess_e2e_perm', { phase: 'running' });
            upsert('sess_e2e_perm', { phase: 'running', pendingInteraction: { kind: 'permission', interactionId: 'i1', toolName: 'Bash' } });
            upsert('sess_e2e_perm', { phase: 'running' });
            upsert('sess_e2e_perm', { phase: 'completedSuccess' });
            post({ step: 'fed-sess-perm' });

            post({ step: 'done', active: window.__zcTaskProto.isActive() });
          }

          // 先等真实帧把当前会话状态解出来（证明包装层→判定器这段真的在跑），再喂构造帧
          function run(deadline) {
            if (!window.__zcTaskProto) { setTimeout(function () { run(deadline); }, 200); return; }
            var ins = window.__zcTaskProto.inspect();
            var hasReal = false;
            for (var s in ins.sessions) { if (ins.sessions[s].phase) hasReal = true; }
            if (!hasReal && Date.now() < deadline) {
              post({ step: 'waiting', stats: ins.stats });
              setTimeout(function () { run(deadline); }, 1000);
              return;
            }
            post({ step: 'start', hasReal: hasReal, inspect: ins });
            feedAll();
          }
          setTimeout(function () { run(Date.now() + 45000); }, 1500);
        })();
        """

    /// 追加一条测试回执/通知记录到本地 JSONL；失败静默。
    static func append(file: String, line: String) {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("ZCodeRemote", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let url = dir.appendingPathComponent(file)
        guard let data = (line + "\n").data(using: .utf8) else { return }
        if let handle = try? FileHandle(forWritingTo: url) {
            handle.seekToEndOfFile()
            handle.write(data)
            try? handle.close()
        } else {
            try? data.write(to: url)
        }
    }
}
