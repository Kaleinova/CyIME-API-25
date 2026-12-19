#!/usr/bin/env python3
"""扫描 release APK 里「我们自己代码」调用到的、高于 minSdk 的 Android 平台 API。

为什么不用 lint：本仓库 `./gradlew :app:lintRelease` 会在 `lintAnalyzeRelease` 阶段被
Kotlin 插件抛 `findFirCompiledSymbol only works on compiled declarations`（AGP 9 + K2
分析 build.gradle.kts 的已知问题），跑十几分钟后失败，拿不到 NewApi 结果。这里直接扫
dex：快（1 分钟内）、不依赖设备、结果可 diff。

做法：
  1. 用 R8 的 mapping.txt 把混淆后的类名还原成原类名；
  2. 用 dexdump -d 反汇编每个类，只保留调用方属于本项目的指令；
  3. 指令里引用的 android.*/java.* 成员，查 platforms/android-XX/data/api-versions.xml
     的 since，取「类 since」与「成员 since」的较大值；
  4. 与基线文件比较：基线里有的算已知（已人工确认有 AndroidPlatform 守卫），
     新增的条目就是本次改动引入的越级调用，退出码 1。

用法：
  python3 tools/api_compat/scan.py \
      --apk app/build/outputs/apk/release/CyIME-*-arm64-v8a.apk \
      --mapping app/build/outputs/mapping/release/mapping.txt \
      --api-xml "$ANDROID_HOME/platforms/android-36/data/api-versions.xml" \
      --dexdump "$ANDROID_HOME/build-tools/35.0.0/dexdump" \
      --baseline tools/api_compat/baseline.txt \
      --report out/api-compat-report.txt

  第一次或确认整批新条目都安全后，用 --write-baseline 更新基线。
"""

from __future__ import annotations

import argparse
import io
import os
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile

DEFAULT_PREFIXES = ("com.kingzcheung.xime", "com.cyletix")

CLASS_RE = re.compile(r"^  Class descriptor  : '(L[^;]+;)'")
REF_RE = re.compile(r"(L[^;\s]+;)\.([^:\s]+):(\S+)")
INSN_RE = re.compile(r"^[0-9a-f]{6}: ")


def load_mapping(path: str) -> dict[str, str]:
    """mapping.txt: `原类名 -> 混淆类名:`，只取类级映射。"""
    obf2orig: dict[str, str] = {}
    with io.open(path, encoding="utf-8", errors="replace") as handle:
        for line in handle:
            if not line or line[0] == " " or line.startswith("#"):
                continue
            line = line.rstrip("\r\n")
            if line.endswith(":"):
                match = re.match(r"^(.*) -> (.*):$", line)
                if match:
                    obf2orig[match.group(2)] = match.group(1)
    return obf2orig


def load_api_xml(path: str) -> dict[str, tuple[int, dict[str, int]]]:
    """api-versions.xml 的类名是 `android/view/WindowInsets` 这种斜杠形式。"""
    api: dict[str, tuple[int, dict[str, int]]] = {}
    for node in ET.parse(path).getroot().iter("class"):
        members = {
            child.get("name"): int(child.get("since", "1"))
            for child in node
            if child.tag in ("method", "field")
        }
        api[node.get("name")] = (int(node.get("since", "1")), members)
    return api


def extract_dex(apk: str, work: str) -> list[str]:
    os.makedirs(work, exist_ok=True)
    dex_files: list[str] = []
    with zipfile.ZipFile(apk) as archive:
        for name in archive.namelist():
            if re.match(r"^classes\d*\.dex$", name):
                target = os.path.join(work, name)
                with archive.open(name) as source, open(target, "wb") as sink:
                    sink.write(source.read())
                dex_files.append(target)
    return dex_files


def scan_dex(
    dex: str,
    dexdump: str,
    obf2orig: dict[str, str],
    api: dict[str, tuple[int, dict[str, int]]],
    prefixes: tuple[str, ...],
    max_sdk: int,
    found: dict[tuple[str, str, str], tuple[int, int, set[str]]],
) -> None:
    proc = subprocess.Popen(
        [dexdump, "-d", dex], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=1 << 20
    )
    assert proc.stdout is not None
    original: str | None = None
    for raw in proc.stdout:
        line = raw.decode("utf-8", "replace")
        if line.startswith("  Class descriptor"):
            match = CLASS_RE.match(line)
            if not match:
                original = None
                continue
            caller = match.group(1)[1:-1].replace("/", ".")
            original = obf2orig.get(caller, caller)
            continue
        if original is None or not original.startswith(prefixes):
            continue
        if not INSN_RE.match(line):
            continue
        for ref in REF_RE.finditer(line):
            owner = ref.group(1)[1:-1].replace("/", ".")
            if not (owner.startswith("android.") or owner.startswith("java.")):
                continue
            member = ref.group(2) + ref.group(3)
            info = api.get(owner.replace(".", "/"))
            if info is None:
                class_since, member_since = 999, 999
            else:
                class_since = info[0]
                member_since = info[1].get(member, class_since)
            required = max(class_since, member_since)
            if required <= max_sdk:
                continue
            entry = found.setdefault((owner, member, required), (required, 0, set()))
            count = entry[1] + 1
            callers = entry[2]
            if len(callers) < 3:
                callers = callers | {original}
            found[(owner, member, required)] = (required, count, callers)
    proc.wait()


def format_line(owner: str, member: str, required: int) -> str:
    return f"API{required}\t{owner}\t{member}"


def emit_github(level: str, title: str, message: str) -> None:
    """打印 GitHub Actions 的 workflow command，变成 check-run annotation。

    job 日志的 REST 接口要 admin 权限（公开仓库也读不到），annotation 是公开可读的：
    失败时不用下载 artifact、也不用人工贴日志，直接读
    /repos/<owner>/<repo>/check-runs/<id>/annotations 就能知道是哪几条、谁调的。
    """
    message = message.replace("%", "%25").replace("\r", "").replace("\n", "%0A")
    title = title.replace("%", "%25").replace("\r", "").replace("\n", " ")[:120]
    print(f"::{level} title={title}::{message[:4000]}")


def read_baseline(path: str) -> set[tuple[str, str]]:
    known: set[tuple[str, str]] = set()
    if not os.path.isfile(path):
        return known
    with io.open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) >= 3:
                known.add((parts[1], parts[2]))
    return known


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--apk", required=True, help="release APK（已 R8，带 mapping 对应的混淆名）")
    parser.add_argument("--mapping", required=True, help="R8 mapping.txt，用来把混淆类名还原")
    parser.add_argument("--api-xml", required=True, help="platforms/android-XX/data/api-versions.xml 或 sdk 下的 api-versions.xml")
    parser.add_argument("--dexdump", default=shutil.which("dexdump") or "dexdump", help="build-tools 里的 dexdump")
    parser.add_argument("--baseline", default="tools/api_compat/baseline.txt", help="已知（已核对）的条目")
    parser.add_argument("--write-baseline", action="store_true", help="把本次扫描结果写成基线，不判失败")
    parser.add_argument("--max-sdk", type=int, default=25, help="minSdk；高于它的调用都列出来")
    parser.add_argument("--prefixes", default=",".join(DEFAULT_PREFIXES), help="只统计这些包名开头的调用方")
    parser.add_argument("--report", default="api-compat-report.txt", help="完整清单输出路径")
    parser.add_argument("--annotations", action="store_true",
                        help="把结果写成 GitHub Actions annotation（CI 里默认开，GITHUB_ACTIONS=true 时自动启用）")
    args = parser.parse_args()

    if not shutil.which(args.dexdump) and not os.path.isfile(args.dexdump):
        print(f"dexdump 找不到：{args.dexdump}", file=sys.stderr)
        return 2

    obf2orig = load_mapping(args.mapping)
    api = load_api_xml(args.api_xml)
    prefixes = tuple(part for part in args.prefixes.split(",") if part)
    found: dict[tuple[str, str, str], tuple[int, int, set[str]]] = {}
    work = tempfile.mkdtemp(prefix="api-compat-")
    try:
        dex_files = extract_dex(args.apk, work)
        if not dex_files:
            print(f"APK 里没有 classes*.dex：{args.apk}", file=sys.stderr)
            return 2
        for dex in dex_files:
            scan_dex(dex, args.dexdump, obf2orig, api, prefixes, args.max_sdk, found)
    finally:
        shutil.rmtree(work, ignore_errors=True)

    rows = sorted(found.items(), key=lambda item: (item[0][0], item[0][1]))
    with io.open(args.report, "w", encoding="utf-8", newline="\n") as report:
        report.write(f"# {args.apk}\n# minSdk={args.max_sdk} 引用的更高版本平台 API（{len(rows)} 条）\n")
        for (owner, member, _), (required, count, callers) in rows:
            report.write(f"{format_line(owner, member, required)}\t×{count}\t{', '.join(sorted(callers))}\n")

    current = {(owner, member, required) for (owner, member, _), (required, _, _) in rows}
    if args.write_baseline:
        os.makedirs(os.path.dirname(os.path.abspath(args.baseline)), exist_ok=True)
        with io.open(args.baseline, "w", encoding="utf-8", newline="\n") as out:
            out.write(f"# 已核对的越级 API 调用基线（minSdk {args.max_sdk}）。每项都确认过调用处有 AndroidPlatform 守卫，\n")
            out.write("# 或者是把越界调用包在 runCatching（catch Throwable）里的兜底路径。新增条目会让 CI 失败，改完确认再更新这里。\n")
            for owner, member, required in sorted(current):
                out.write(format_line(owner, member, required) + "\n")
        print(f"已写入基线 {args.baseline}：{len(current)} 条")
        return 0

    known = {(owner, member) for owner, member, _ in current}
    baseline = read_baseline(args.baseline)
    new_entries = sorted(known - baseline)
    gone_entries = sorted(baseline - known)
    annotate = args.annotations or os.environ.get("GITHUB_ACTIONS") == "true"

    print(f"扫描完成：{len(current)} 条越级调用（minSdk {args.max_sdk}），基线 {len(baseline)} 条")
    print(f"完整清单：{args.report}")
    if annotate:
        emit_github("notice", "API 兼容性扫描",
                    f"越级调用 {len(current)} 条，基线 {len(baseline)} 条，新增 {len(new_entries)} 条")
    if gone_entries:
        print(f"基线里已不再出现的 {len(gone_entries)} 条（可以收缩基线）：")
        for owner, member in gone_entries[:10]:
            print(f"  - {owner}.{member}")
    if new_entries:
        print("")
        print(f"发现 {len(new_entries)} 条基线里没有的越级调用（会导致低版本 NoSuchMethodError/NoSuchFieldError）：")
        details = []
        for owner, member in new_entries:
            required = next(req for (o, m, req) in current if (o, m) == (owner, member))
            callers = ", ".join(sorted(found[(owner, member, required)][2]))
            print(f"  API{required}  {owner}.{member}    ← {callers}")
            details.append(f"API{required} {owner}.{member} ← {callers}")
        print("")
        print("要么在调用处加 AndroidPlatform 守卫/换低版本 API，要么确认安全后用 --write-baseline 更新基线。")
        if annotate:
            # GitHub Actions 每一步只保留前 10 条 ::error。之前一条新增发一条 error，1.16.13
            # 一次多出 77 条，第 11 条起（包括汇总）全被丢掉，只剩前 10 条可看。
            # 现在把全部新增按消息长度分块，最多发 9 条 error，保证清单完整可见。
            chunks: list[list[str]] = []
            chunk: list[str] = []
            limit = 3500
            for detail in details:
                if chunk and len("\n".join(chunk + [detail])) > limit:
                    chunks.append(chunk)
                    chunk = []
                chunk.append(detail)
            if chunk:
                chunks.append(chunk)
            if len(chunks) > 9:
                rest = sum(len(part) for part in chunks[9:])
                chunks = chunks[:9]
                chunks[-1].append(f"……另有 {rest} 条，完整清单见 artifact api-compat-report")
            for index, part in enumerate(chunks, 1):
                emit_github("error", f"新增 {len(new_entries)} 条越级调用（{index}/{len(chunks)}）",
                            "\n".join(part) + "\n要么加 AndroidPlatform 守卫，要么确认安全后 --write-baseline 更新基线。")
        _write_step_summary(args, current, baseline, new_entries, found)
        return 1
    _write_step_summary(args, current, baseline, new_entries, found)
    print("没有新增越级调用。")
    return 0


def _write_step_summary(args, current, baseline, new_entries, found) -> None:
    """写 GitHub Actions 的 job summary：annotation 有 10 条上限，完整清单以后从这里看。"""
    path = os.environ.get("GITHUB_STEP_SUMMARY")
    if not path:
        return
    try:
        with io.open(path, "a", encoding="utf-8", newline="\n") as summary:
            summary.write(f"## API 兼容性扫描（minSdk {args.max_sdk}）\n\n")
            summary.write(f"越级调用 {len(current)} 条，基线 {len(baseline)} 条，新增 {len(new_entries)} 条。\n\n")
            if new_entries:
                summary.write("| API | 类 | 成员 | 调用处 |\n| --- | --- | --- | --- |\n")
                for owner, member in new_entries:
                    required = next(req for (o, m, req) in current if (o, m) == (owner, member))
                    callers = ", ".join(sorted(found[(owner, member, required)][2]))
                    summary.write(f"| {required} | `{owner}` | `{member}` | `{callers}` |\n")
    except OSError:
        pass


if __name__ == "__main__":
    sys.exit(main())
