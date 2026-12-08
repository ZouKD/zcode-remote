#!/usr/bin/env python3
"""三端同步校验：协议判定块去空白比对 + 额度模型逐字节比对。

强校验（不一致即退出 1）：
  安卓 ↔ mac 的 PROTOCOL 块——判据是去空白后逐行全等，不是字节数相同
待同步（只告警）：
  iOS 的 PROTOCOL 块，以及 mac ↔ iOS 的额度模型——iOS 暂未跟进本轮修复

用法：
  python3 scripts/check-sync.py           # 强校验失败才返回非零
  python3 scripts/check-sync.py --strict  # 把待同步项也当作失败
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

PROTOCOL_SOURCES = {
    "android": ROOT / "app/src/main/java/dev/zcode/remote/DetectorJs.kt",
    "mac": ROOT / "mac/Sources/Web/TaskDetector.swift",
    "ios": ROOT / "ios/ZCodeRemote/TaskDetector.swift",
}
BLOCK_START = "var __zcProto"
BLOCK_END = "window.__zcTaskProto"

QUOTA_SOURCES = {
    "QuotaModels": (
        ROOT / "mac/Sources/Quota/QuotaModels.swift",
        ROOT / "ios/ZCodeRemote/QuotaModels.swift",
    ),
    "QuotaClient": (
        ROOT / "mac/Sources/Quota/QuotaClient.swift",
        ROOT / "ios/ZCodeRemote/QuotaClient.swift",
    ),
}


def read_block(path: Path) -> list[str]:
    """取出协议判定块的原始行"""
    lines = path.read_text(encoding="utf-8").splitlines()
    start = next((i for i, line in enumerate(lines) if BLOCK_START in line), None)
    if start is None:
        raise SystemExit(f"{path}: 找不到 {BLOCK_START}")
    end = next((i for i, line in enumerate(lines) if BLOCK_END in line and i > start), None)
    if end is None:
        raise SystemExit(f"{path}: 找不到 {BLOCK_END}")
    return lines[start:end + 1]


def strip_ws(line: str) -> str:
    """去掉一行里的全部空白"""
    return re.sub(r"\s+", "", line)


def first_diff(a: list[str], b: list[str]) -> str | None:
    """给出两段行的首个差异描述"""
    for i in range(max(len(a), len(b))):
        x = a[i] if i < len(a) else "<缺失>"
        y = b[i] if i < len(b) else "<缺失>"
        if x != y:
            return f"块内第 {i + 1} 行\n      {x}\n      {y}"
    return None


def main() -> int:
    strict = "--strict" in sys.argv
    blocks = {
        name: [strip_ws(line) for line in read_block(path)]
        for name, path in PROTOCOL_SOURCES.items()
    }

    print("协议判定块（去空白后比对）")
    for name, lines in blocks.items():
        print(f"  {name}: {len(lines)} 行")

    hard_failed = False
    soft_failed = False

    print("\n强校验")
    diff = first_diff(blocks["mac"], blocks["android"])
    if diff is None:
        print("  安卓 ↔ mac：一致")
    else:
        hard_failed = True
        print(f"  安卓 ↔ mac：不一致\n      {diff}")

    print("\n待同步（iOS 未跟进本轮修复）")
    diff = first_diff(blocks["mac"], blocks["ios"])
    if diff is None:
        print("  协议块 mac ↔ iOS：一致")
    else:
        soft_failed = True
        print(f"  协议块 mac ↔ iOS：不一致\n      {diff}")

    for label, (mac_path, ios_path) in QUOTA_SOURCES.items():
        same = mac_path.read_text(encoding="utf-8") == ios_path.read_text(encoding="utf-8")
        if same:
            print(f"  {label} mac ↔ iOS：逐字节相同")
        else:
            soft_failed = True
            print(f"  {label} mac ↔ iOS：已有差异")

    if hard_failed or (strict and soft_failed):
        print("\n校验未通过")
        return 1
    print("\n校验通过")
    return 0


if __name__ == "__main__":
    sys.exit(main())
