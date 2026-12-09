#!/usr/bin/env node
// 协议判定块的行为回归：三端的 PROTOCOL 块原样抽出，在桩环境里用与线上一致的消息形态驱动
//
// 用法：node scripts/proto-regression.js

const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');
const SOURCES = {
  android: 'app/src/main/java/dev/zcode/remote/DetectorJs.kt',
  mac: 'mac/Sources/Web/TaskDetector.swift',
  ios: 'ios/ZCodeRemote/TaskDetector.swift',
};
const BLOCK_START = 'var __zcProto';
const BLOCK_END = 'window.__zcTaskProto';

function readBlock(relPath) {
  const lines = fs.readFileSync(path.join(ROOT, relPath), 'utf8').split('\n');
  const start = lines.findIndex((line) => line.includes(BLOCK_START));
  const end = lines.findIndex(
    (line, i) => i > start && line.includes(BLOCK_END),
  );
  if (start < 0 || end < 0) throw new Error(relPath + ': 找不到协议判定块');
  return lines.slice(start, end + 1).join('\n');
}

// 每个用例一份全新的检测器，页面内存里「已通知过什么」不跨用例残留
function createDetector(src, hidden) {
  const emitted = [];
  const page = { hidden };
  globalThis.document = page;
  globalThis.postTask = (ev) => emitted.push(ev);
  globalThis.window = globalThis;
  (0, eval)(src);
  return {
    emitted,
    feed: (msg) => globalThis.__zcTaskProto.feed(msg),
    setHidden: (value) => {
      page.hidden = value;
    },
  };
}

function varint(n) {
  const out = [];
  while (n > 127) {
    out.push((n & 127) | 128);
    n >>>= 7;
  }
  out.push(n);
  return Buffer.from(out);
}

// vscode IPC 帧：帧头 [type, requestId] + 帧体 JSON，首字节 4 是数组标签
function ipcFrame(body) {
  const json = Buffer.from(JSON.stringify(body), 'utf8');
  return Buffer.concat([
    Buffer.from([4, 2, 6, 1, 1, 1, 0, 5]),
    varint(json.length),
    json,
  ]);
}

let seq = 0;

// 页面收到的一条 WebSocket 消息：单分片的 rpc-frame
function ws(topic, payload) {
  const dataBase64 = ipcFrame({ topic, payload }).toString('base64');
  return JSON.stringify({
    type: 'data',
    payload: {
      zcode_type: 'rpc-frame',
      messageSeq: ++seq,
      fragmentIndex: 0,
      fragmentCount: 1,
      dataBase64,
    },
  });
}

let clock = 1000;

// meta.updatedAt 单调递增，避免触发「重连重放旧帧」的丢弃
const task = (id, liveStatus, phase, activity) => ({
  address: { taskId: id },
  liveStatus,
  meta: { taskId: id, title: '会话' + id, updatedAt: ++clock },
  membership: { pinned: false, archived: false, active: true },
  sourceAvailability: 'online',
  activity: {
    phase,
    lastActivityAt: clock,
    hasBackgroundWork: false,
    ...activity,
  },
});
const session = (id, phase, extra) => ({
  sessionId: id,
  workspaceId: 'ws',
  title: '会话' + id,
  phase,
  ...extra,
});
const snapshot = (extra) => ({
  kind: 'snapshot',
  snapshot: { protocolVersion: 1, logEpoch: 'e', ...extra },
});
const deltas = (...items) => ({ kind: 'deltas', deltas: items });

const taskUpsert = (t) =>
  ws('controller/tasks-index', deltas({ op: 'task.upserted', task: t }));

// 订阅重建时整份重下发的基线快照，顺序与线上一致：工作区 → 任务索引 → 会话索引
const baseline = (tasks, sessions) => [
  ws('controller/workspaces', snapshot({ workspaces: [] })),
  ws('controller/tasks-index', snapshot({ tasks })),
  ws('sessions-index/ws', snapshot({ workspaceId: 'ws', sessions })),
];

// 正在等待用户确认的会话：任务索引上是 liveStatus=waiting，会话索引上是确权计数
const waiting = (id) => ({
  task: task(id, 'waiting', 'running', {
    pendingInteractions: { permissionCount: 1, userInputCount: 0 },
  }),
  session: session(id, 'running', {
    pendingInteractionSummary: { permissionCount: 1, userInputCount: 0 },
  }),
});

const CASES = [
  {
    name: '桥接存续期间转入等待，增量到达',
    hidden: true,
    steps: () => [
      taskUpsert(task('s1', 'running', 'running')),
      taskUpsert(waiting('s1').task),
    ],
    expected: ['needsPermission'],
  },
  {
    name: '断连期间转入等待，重连快照后没有增量',
    hidden: true,
    steps: () => {
      const w = waiting('s1');
      return [
        taskUpsert(task('s1', 'running', 'running')),
        ...baseline([w.task], [w.session]),
      ];
    },
    expected: ['needsPermission'],
  },
  {
    name: '断连期间转入等待，重连快照后又重放了等待增量',
    hidden: true,
    steps: () => {
      const w = waiting('s1');
      return [
        taskUpsert(task('s1', 'running', 'running')),
        ...baseline([w.task], [w.session]),
        taskUpsert(waiting('s1').task),
      ];
    },
    expected: ['needsPermission'],
  },
  {
    name: '断连期间转入等待，用户在电脑上确认后任务完成',
    hidden: true,
    steps: () => {
      const w = waiting('s1');
      return [
        taskUpsert(task('s1', 'running', 'running')),
        ...baseline([w.task], [w.session]),
        taskUpsert(task('s1', 'completed', 'completedSuccess')),
      ];
    },
    expected: ['needsPermission', 'completed'],
  },
  {
    name: '别的工作区的任务在等待，只出现在任务索引快照里',
    hidden: true,
    steps: () => baseline([waiting('s9').task], []),
    expected: ['needsPermission'],
  },
  {
    name: '同一次等待期间反复重连',
    hidden: true,
    steps: () => {
      const w = waiting('s1');
      return [
        ...baseline([w.task], [w.session]),
        ...baseline([w.task], [w.session]),
      ];
    },
    expected: ['needsPermission'],
  },
  {
    name: '页面停在会话视图时重连，三个快照说的是同一次等待',
    hidden: true,
    steps: () => {
      const w = waiting('s1');
      const view = snapshot({
        sessionId: 's1',
        seq: 5,
        revision: 1,
        control: { phase: 'running' },
        meta: { title: '会话s1' },
        pendingInteractions: [
          { interactionId: 'p1', payload: { kind: 'permission' } },
        ],
      });
      return [...baseline([w.task], [w.session]), ws('conversation/s1', view)];
    },
    expected: ['needsPermission'],
  },
  {
    name: '重连时的等待被确认后，同一会话再次等待',
    hidden: true,
    steps: () => {
      const w = waiting('s1');
      return [
        ...baseline([w.task], [w.session]),
        taskUpsert(task('s1', 'running', 'running')),
        taskUpsert(waiting('s1').task),
      ];
    },
    expected: ['needsPermission', 'needsPermission'],
  },
  {
    name: '等待的是提问而不是授权',
    hidden: true,
    steps: () =>
      baseline(
        [
          task('s1', 'waiting', 'running', {
            pendingInteractions: { permissionCount: 0, userInputCount: 1 },
          }),
        ],
        [
          session('s1', 'running', {
            pendingInteraction: {
              interactionId: 'p1',
              kind: 'userInput',
              toolName: 'AskUserQuestion',
            },
          }),
        ],
      ),
    expected: ['needsInput'],
  },
  {
    name: '快照里已完成与失败的历史任务不产生通知',
    hidden: true,
    steps: () =>
      baseline(
        [
          task('h1', 'completed', 'completedSuccess'),
          task('h2', 'error', 'error'),
          task('h3', 'idle', 'draft'),
        ],
        [],
      ),
    expected: [],
  },
  {
    name: '断连期间任务已完成，重连快照不补报完成',
    hidden: true,
    steps: () => [
      taskUpsert(task('s1', 'running', 'running')),
      ...baseline([task('s1', 'completed', 'completedSuccess')], []),
    ],
    expected: [],
  },
  {
    name: '用户正看着页面时重连，之后切到后台再重连',
    hidden: false,
    steps: () => {
      const w = waiting('s1');
      return [
        ...baseline([w.task], [w.session]),
        setBackground,
        ...baseline([w.task], [w.session]),
      ];
    },
    expected: [],
  },
  {
    name: '页面不可见时重建基线，已挂起的等待',
    hidden: true,
    steps: () => baseline([waiting('s1').task], [waiting('s1').session]),
    expected: ['needsPermission'],
  },
];

// 步骤序列里可以插入操作检测器的函数，模拟页面可见性变化这类消息之外的事件
const setBackground = (d) => d.setHidden(true);

function run(src, c) {
  const d = createDetector(src, c.hidden);
  for (const step of c.steps()) {
    if (typeof step === 'function') step(d);
    else d.feed(step);
  }
  return d.emitted.map((ev) => ev.outcome);
}

function main() {
  let failed = 0;
  for (const [name, relPath] of Object.entries(SOURCES)) {
    const src = readBlock(relPath);
    console.log(`\n${name}  ${relPath}`);
    for (const c of CASES) {
      const actual = run(src, c);
      const ok = JSON.stringify(actual) === JSON.stringify(c.expected);
      if (!ok) failed++;
      console.log(`  ${ok ? '通过' : '失败'}  ${c.name}`);
      if (!ok)
        console.log(
          `        期望 ${JSON.stringify(c.expected)}\n        实际 ${JSON.stringify(actual)}`,
        );
    }
  }
  console.log(failed ? `\n回归未通过：${failed} 项` : '\n回归通过');
  return failed ? 1 : 0;
}

process.exit(main());
