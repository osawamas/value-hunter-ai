"""Generate and copy two new Titan diagnostics using its existing share screens."""
import argparse
import hashlib
import io
import json
import os
from datetime import datetime, timezone
from pathlib import Path
import re
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET
import zipfile

PACKAGE = "jp.valuehunter.privatewatch.wp100trial4"
CERT = "d1cd3619f1fcae013a5486e4b565019c54e057aafb1dfecc80e1d4de745ee69f"
REMOTE = "cache/shared-reports/"
ADB_XML = "/data/local/tmp/vh-diag-collector.xml"
NAME = re.compile(r"(?:vh-dev-\d+\.zip|valuehunter-\d+\.txt)\Z")
SECRET = re.compile(r"(?im)(?:authorization[\"']?\s*[:=]\s*[\"']?bearer\s+|\b(?:api[-_ ]?key|apca-api-secret-key|"
                    r"client[-_ ]?secret|access[-_ ]?token|refresh[-_ ]?token)\b[\"']?\s*[:=]\s*[\"']?)"
                    r"[A-Za-z0-9_./+~=-]{16,}")


class CollectError(Exception):
    pass


def command(argv, timeout=25):
    try:
        result = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout, check=True)
        return result.stdout
    except FileNotFoundError as error:
        raise CollectError("adbが必要です。Android SDK Platform-ToolsをPATHに追加してください。") from error
    except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
        # Command failures may contain device details. Do not print their output.
        raise CollectError("ADB応答に失敗しました。USB接続と端末の操作可能状態を確認してください。") from error


def select_serial(listing, requested=None):
    entries = {}
    for line in listing.splitlines():
        fields = line.split()
        if len(fields) >= 2 and fields[0] != "List" and not line.startswith("*"):
            entries[fields[0]] = fields[1]
    if requested is None:
        if len(entries) != 1:
            raise CollectError("接続端末を1台にするか、--serialでTitanを明示してください。")
        requested = next(iter(entries))
    if not re.fullmatch(r"[A-Za-z0-9._:-]+", requested) or entries.get(requested) != "device":
        raise CollectError("選択した端末は接続済み・USBデバッグ承認済みではありません。")
    if requested.startswith("emulator-"):
        raise CollectError("このコマンドの対象はTitan実機です。")
    return requested


def newest_name(before, after, suffix):
    names = sorted(name for name in after - before if NAME.fullmatch(name) and name.endswith(suffix))
    if len(names) > 1:
        raise CollectError("複数の新規診断を検出しました。別の診断生成を終了して再実行してください。")
    return names[0] if names else None


def safe_text(payload):
    try:
        text = payload.decode("utf-8")
    except UnicodeError as error:
        raise CollectError("診断テキストのUTF-8形式を確認できません。") from error
    if SECRET.search(text):
        raise CollectError("認証情報に似た文字列を検出したため、保存を中止しました。")
    return text


def validate_reports(archive_bytes, text_bytes, build, device_from, device_until):
    try:
        with zipfile.ZipFile(io.BytesIO(archive_bytes)) as archive:
            entries = archive.infolist()
            names = {part.filename for part in entries}
            if (len(entries) > 64 or len(entries) != len(names) or sum(part.file_size for part in entries) > 48 * 1024 * 1024
                    or any(not re.fullmatch(r"[A-Za-z0-9._-]+\.(?:jsonl?|txt)", name) for name in names)
                    or not {"manifest.json", "summary.txt"} <= names or archive.testzip() is not None):
                raise CollectError("ZIPの構成またはCRCを確認できません。")
            for part in entries:
                safe_text(archive.read(part))
            manifest = json.loads(archive.read("manifest.json"))
        stamp = datetime.fromisoformat(manifest["captured_at"].replace("Z", "+00:00"))
        revision = manifest["build_revision"]
        summary = safe_text(text_bytes)
        package_header = re.search(r"(?m)^アプリ:\s*.*（ビルド (\d+)） · " + re.escape(PACKAGE)
                                   + r" · ([a-f0-9]{40})$", summary)
        if (manifest["schema"] != "vh-development-diagnostics-v1" or manifest["signer_sha256"] != CERT
                or f"（ビルド {build}）" not in manifest["app_version"] or not re.fullmatch(r"[a-f0-9]{40}", revision)
                or stamp.tzinfo is None or not device_from - 2 <= stamp.timestamp() <= device_until + 2
                or not package_header or package_header.groups() != (str(build), revision)):
            raise CollectError("実機のビルド・署名・生成時刻の照合に失敗しました。")
        return stamp
    except (zipfile.BadZipFile, ValueError, TypeError, KeyError, AttributeError, RuntimeError, OverflowError) as error:
        raise CollectError("診断ZIPまたはTXTの整合性を確認できません。") from error


def bounds(node):
    raw = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    if raw:
        x1, y1, x2, y2 = map(int, raw.groups())
        if x2 > x1 and y2 > y1:
            return x1, y1, x2, y2
    return None


def target_for(root, labels):
    for label in labels:
        hits = {bounds(node) for node in root.iter("node")
                if node.get("package") == PACKAGE and node.get("enabled") != "false"
                and (node.get("clickable") == "true" or node.get("class") == "android.widget.Button")
                and label in (node.get("text", ""), node.get("content-desc", "")) and bounds(node)}
        if len(hits) > 1:
            raise CollectError("対象ボタンの位置を一意に確認できません。")
        if hits:
            return next(iter(hits))
    return None


class Titan:
    def __init__(self, serial):
        self.prefix = ["adb", "-s", serial]

    def adb(self, *args, timeout=25):
        return command(self.prefix + list(args), timeout)

    def shell(self, *args, timeout=25):
        return self.adb("shell", *args, timeout=timeout).decode("utf-8", errors="replace").strip()

    def now(self):
        return int(self.shell("date", "+%s"))

    def package_info(self):
        model = self.shell("getprop", "ro.product.model")
        sdk = self.shell("getprop", "ro.build.version.sdk")
        if not re.search(r"\bWP100[\s_-]*TITAN\b", model, re.I) or sdk != "35":
            raise CollectError("Titan（WP100 Titan / API 35）を確認できません。")
        match = re.search(r"\bversionCode=(68|69)\b", self.shell("dumpsys", "package", PACKAGE))
        if not match:
            raise CollectError("WP100 Titan向けの対象ビルド68・69を確認できません。")
        if not re.search(r"\buid=\d+", self.shell("run-as", PACKAGE, "id")):
            raise CollectError("対象アプリのアプリ専用領域を確認できません。")
        return int(match.group(1))

    def unlocked(self):
        power = self.shell("dumpsys", "power")
        window = self.shell("dumpsys", "window", "policy")
        if "mWakefulness=Awake" not in power or re.search(
                r"(?:mKeyguardShowing|mShowingLockscreen|isStatusBarKeyguard|showingAndNotOccluded|inputRestricted|mInputRestricted)\s*[=:]\s*true", window):
            raise CollectError("Titanをロック解除して画面を点灯した状態で実行してください。")

    def focus(self):
        state = self.shell("dumpsys", "window", "windows")
        return "\n".join(line for line in state.splitlines() if "mCurrentFocus=" in line)

    def launch(self):
        self.unlocked()
        if PACKAGE not in self.focus():
            self.shell("am", "start", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-p", PACKAGE)

    def files(self):
        listing = self.shell(f"run-as {PACKAGE} sh -c 'if [ -d cache/shared-reports ]; then ls -1 cache/shared-reports; fi'")
        return {entry for entry in listing.splitlines() if NAME.fullmatch(entry)}

    def ui(self):
        self.unlocked()
        focus = self.focus()
        if PACKAGE not in focus:
            return None
        try:
            self.shell("rm", "-f", ADB_XML)
            self.shell("uiautomator", "dump", ADB_XML, timeout=12)
            return ET.fromstring(self.adb("exec-out", "cat", ADB_XML))
        except (CollectError, ET.ParseError):
            return None
        finally:
            self.shell("rm", "-f", ADB_XML)

    def tap(self, rectangle):
        x1, y1, x2, y2 = rectangle
        if PACKAGE not in self.focus():
            raise CollectError("診断操作中に別画面へ変わりました。")
        self.shell("input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))

    def generate(self, suffix, timeout):
        before = self.files()
        deadline = time.monotonic() + timeout
        action = "開発用完全診断ZIPを共有" if suffix == ".zip" else "診断レポートをTXTで共有"
        in_share = False
        for _ in range(30):
            if time.monotonic() >= deadline:
                break
            root = self.ui()
            if root is None:
                time.sleep(1)
                continue
            hit = target_for(root, (action,))
            if hit:
                self.tap(hit)
                break
            move = ("診断レポートをTXTで共有", "開発用完全診断ZIPを共有")
            in_share = in_share or target_for(root, ("簡易診断をコピー", *move)) is not None
            navigation = None if in_share else target_for(root, ("端末の詳細診断", "共有", "共有レポート", "診断"))
            if navigation:
                self.tap(navigation)
            else:
                scroll = next((bounds(node) for node in root.iter("node") if node.get("package") == PACKAGE
                               and node.get("scrollable") == "true" and bounds(node)), None)
                if scroll is None:
                    raise CollectError("採用済みの診断画面を確認できません。開いているダイアログを閉じて再実行してください。")
                x1, y1, x2, y2 = scroll
                x = (x1 + x2) // 2
                low, high = y1 + (y2-y1)//4, y1 + 3 * (y2-y1)//4
                origin, end = (low, high) if suffix == ".zip" and in_share else (high, low)
                self.shell("input", "swipe", str(x), str(origin), str(x), str(end), "330")
            time.sleep(0.5)
        else:
            raise CollectError("診断共有ボタンを確認できません。")
        if time.monotonic() >= deadline:
            raise CollectError("診断画面の表示待ちがタイムアウトしました。")
        stable = None
        while time.monotonic() < deadline:
            new = newest_name(before, self.files(), suffix)
            focus = self.focus()
            if new and re.search(r"(?:ChooserActivity|ResolverActivity)", focus):
                meta = self.stat(new)
                if meta == stable and meta[0] > 0:
                    self.shell("input", "keyevent", "KEYCODE_BACK")
                    return new
                stable = meta
            time.sleep(1)
        raise CollectError("新規診断の生成完了を確認できません。共有先への送信は行っていません。")

    def stat(self, name):
        if not NAME.fullmatch(name):
            raise CollectError("未承認の診断ファイル名です。")
        size, modified = self.shell("run-as", PACKAGE, "stat", "-c", "%s:%Y", REMOTE + name).split(":", 1)
        return int(size), int(modified)

    def sha(self, name):
        value = self.shell("run-as", PACKAGE, "sha256sum", REMOTE + name).partition(" ")[0]
        if not re.fullmatch(r"[a-f0-9]{64}", value):
            raise CollectError("端末側ファイルのSHA-256を確認できません。")
        return value

    def transfer(self, name, device_from):
        size, modified = self.stat(name)
        if modified < device_from - 2 or not 0 < size <= 16 * 1024 * 1024:
            raise CollectError("現在の実行で作成されたサイズ内の診断を確認できません。")
        initial = self.sha(name)
        data = self.adb("exec-out", "run-as", PACKAGE, "cat", REMOTE + name, timeout=60)
        if len(data) != size or hashlib.sha256(data).hexdigest() != initial or self.sha(name) != initial:
            raise CollectError("転送前後のサイズまたはSHA-256が一致しません。")
        return data


def collect(device, destination, timeout):
    build = device.package_info()
    device.launch()
    start = device.now()
    archive_name = device.generate(".zip", timeout)
    text_name = device.generate(".txt", timeout)
    text = device.transfer(text_name, start)
    archive = device.transfer(archive_name, start)
    stamp = validate_reports(archive, text, build, start, device.now())
    destination.mkdir(parents=True, exist_ok=True)
    target = destination / f"VH_Titan_B{build}_{stamp.astimezone(timezone.utc):%Y%m%d_%H%M%SZ}"
    if target.exists():
        raise CollectError("同時刻の出力フォルダが既にあります。")
    with tempfile.TemporaryDirectory(prefix=".vh-titan-", dir=destination) as temp:
        staged = Path(temp) / "verified"
        staged.mkdir(mode=0o700)
        (staged / "diagnostics.zip").write_bytes(archive)
        (staged / "report.txt").write_bytes(text)
        staged.rename(target)
    return target


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial")
    parser.add_argument("--out-dir", type=Path, default=Path.home() / "Desktop")
    parser.add_argument("--timeout", type=int, default=120, help="seconds per report")
    args = parser.parse_args()
    if not 30 <= args.timeout <= 240:
        parser.error("--timeout must be 30–240 seconds")
    os.umask(0o077)
    try:
        listing = command(["adb", "devices"]).decode("utf-8")
        serial = select_serial(listing, args.serial)
        target = collect(Titan(serial), args.out_dir.expanduser(), args.timeout)
    except (CollectError, OSError, UnicodeError, ValueError) as error:
        parser.exit(1, f"{error}\n" if isinstance(error, CollectError) else "診断を検証または保存できませんでした。\n")
    print(f"保存済み {target}")


if __name__ == "__main__":
    main()
