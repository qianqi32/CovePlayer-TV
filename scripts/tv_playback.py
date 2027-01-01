"""在空白 Android TV API 23 专用模拟器上验证真实播放器、进度和队列。"""

import argparse
import json
import re
import shlex
import subprocess
import tempfile
import time
from pathlib import Path
from xml.etree import ElementTree


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("serial", help="CoveNightTV23 的 adb 序列号")
parser.add_argument("variant", choices=("modern", "lite"))
parser.add_argument("cases", nargs="*", help="默认运行该版本的全部场景")
args = parser.parse_args()
package = "com.coveplayer.tv" + (".lite" if args.variant == "lite" else "")
files = f"file:///data/data/{package}/files"
first, second = f"{files}/cove-a.mp4", f"{files}/cove-b.mp4"
queue = json.dumps([[first, "A.mp4", ""], [second, "B.mp4", ""]])


def adb(*command):
    return subprocess.check_output(["adb", "-s", args.serial, *command], timeout=25).decode().strip()


def shell(*command):
    return adb("shell", shlex.join(command))


def sql(statement):
    return shell("run-as", package, "sqlite3", "databases/playback-state-v1.db", statement)


def prepare():
    if not re.fullmatch(r"emulator-\d+", args.serial) or adb("emu", "avd", "name").splitlines()[0] != "CoveNightTV23":
        raise RuntimeError("仅允许使用专用模拟器 CoveNightTV23")
    if shell("getprop", "ro.build.version.sdk") != "23" or "1280x720" not in shell("wm", "size"):
        raise RuntimeError("需要 API 23、1280×720 Android TV")
    for name in ("accounts-v1.db", "playback-state-v1.db"):
        if shell("run-as", package, "ls", "databases/" + name) != "databases/" + name:
            raise RuntimeError("请先启动一次 Debug 应用")
    accounts = shell("run-as", package, "sqlite3", "databases/accounts-v1.db", "select count(*) from accounts;")
    existing = sql("select value from preferences where namespace='localMedia' and name='queue';")
    if accounts != "0" or (existing != queue and sql("select count(*) from preferences;") != "0"):
        raise RuntimeError("请使用已启动一次的空白 Debug 安装或上次回归的专用队列")
    shell("am", "force-stop", package)
    with tempfile.TemporaryDirectory() as temp:
        clip = Path(temp) / "cove-a.mp4"
        subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=24",
                        "-t", "20", "-c:v", "libx264", "-profile:v", "baseline", "-pix_fmt", "yuv420p", str(clip)],
                       check=True, timeout=30)
        adb("push", str(clip), "/data/local/tmp/cove-a.mp4")
    shell("run-as", package, "mkdir", "-p", "files")
    for name in ("cove-a.mp4", "cove-b.mp4"):
        shell("run-as", package, "cp", "/data/local/tmp/cove-a.mp4", "files/" + name)


def wait_for(condition, description, timeout=12):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if condition():
            return
        time.sleep(0.2)
    raise AssertionError(f"等待超时 · {description}")


def screen():
    path = "/data/local/tmp/cove-view.xml"
    if "dumped" not in shell("uiautomator", "dump", "--compressed", path):
        raise RuntimeError("无法读取当前窗口")
    root = ElementTree.fromstring(adb("exec-out", "cat", path))
    return [node for node in root.iter("node") if node.get("package") == package]


def focused(nodes, label):
    # 焦点落在可点击的选项行，标题由其子 TextView 绘制。
    return any(child.get("text") == label for row in nodes if row.get("clickable") == row.get("focused") == "true"
               for child in row.iter("node"))


def tap(label):
    for node in screen():
        if label in (node.get("text"), node.get("content-desc")):
            left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
            shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))
            time.sleep(0.4)
            return
    raise AssertionError(f"找不到 {label}")


def key(name):
    shell("input", "keyevent", "KEYCODE_" + name)


def position(uri=first):
    return int(sql(f"select value from preferences where namespace='localMedia' and name='position-{uri}';"))


def session(title, state):
    status = shell("dumpsys", "media_session")
    return package in status and title in status and f"state={state}," in status


def last_engine():
    events = shell("run-as", package, "cat", "shared_prefs/tv-diagnostics.xml")
    return re.findall(r"(\d+) 启动内核 (ExoPlayer|MPV|MDK)", events)[-1]


def start(case, engine):
    # 停进程后一次性写入两个本地样本和播放选项，避免与内存中的偏好副本竞争。
    shell("am", "force-stop", package)
    automatic = int(case != "manual")
    sql(f"""insert or replace into preferences(namespace,name,type,value) values
        ('localMedia','queue','string','{queue}'),
        ('localMedia','position-{first}','long','0'),
        ('localMedia','position-{second}','long','0'),
        ('localMedia','markers-{first}-credits','long','4000'),
        ('playback','skipCreditsPolicy','string','自动跳过'),
        ('playback','kernel','string','{engine}'),
        ('playback','next','boolean','{automatic}');""")
    shell("am", "start", "-W", "-n", package + "/com.coveplayer.client.MainActivity")
    wait_for(lambda: any("本地与网络" in (node.get("text"), node.get("content-desc")) for node in screen()), "登录页")
    tap("本地与网络")
    shell("input", "swipe", "640", "582", "640", "210", "450")
    time.sleep(0.4)
    tap("播放队列")
    tap("A.mp4")
    if not focused(screen(), "从这里播放"):
        key("DPAD_DOWN")
    assert focused(screen(), "从这里播放"), "起播菜单焦点丢失"
    key("DPAD_CENTER")
    wait_for(lambda: session("A.mp4", 3), "A 起播")
    wait_for(lambda: session("A.mp4", 2), "在片尾暂停，等待撤销")
    at = position()
    current = last_engine()
    print(f"{current[1]} · 撤销期进度 {at} ms", flush=True)
    assert current[1] == engine, "起播内核与选择不符"
    assert 3500 <= at <= 6100, "撤销期间错误写入进度"
    return current


def verify_return(title):
    nodes = screen()
    assert any(node.get("text") == "本地播放队列" for node in nodes), "未回到本地队列"
    assert focused(nodes, title), f"队列焦点未恢复到 {title}"
    status = shell("dumpsys", "media_session")
    assert "A.mp4" not in status and "B.mp4" not in status, "仍有播放会话"


def run(case):
    print(args.variant, case, flush=True)
    engine = start(case, {"mpv": "MPV", "mdk": "MDK"}.get(case, "ExoPlayer"))
    if case in ("undo", "seek", "mpv", "mdk"):
        key("1" if case == "seek" else "DPAD_CENTER")
        # 等过撤销期限和首帧超时，核对同一次内核启动与实际播放位置。
        time.sleep(7.2)
        assert session("A.mp4", 3) and last_engine() == engine, "发生误完播或切核"
        key("MEDIA_STOP")
        verify_return("A.mp4")
        at = position()
        assert (7500 <= at <= 11000) if case == "seek" else (9500 <= at <= 14500), at
    elif case == "stop":
        key("MEDIA_STOP")
        time.sleep(7.2)
        verify_return("A.mp4")
        assert 3500 <= position() <= 6100, "停止后丢失续播点"
    else:
        wait_for(lambda: position() == 0, "片尾确认后清除续播点")
        labels = [node.get("text") for node in screen()]
        if case == "manual":
            assert "下一集 · B.mp4" in labels and "取消连播" not in labels, "关闭自动连播仍出现倒计时"
            time.sleep(5.1)
            assert focused(screen(), "立即播放") and "B.mp4" not in shell("dumpsys", "media_session")
            key("DPAD_CENTER")
        else:
            assert "取消连播" in labels and any("秒后播放 · B.mp4" in label for label in labels), "缺少连播倒计时"
            if case == "cancel":
                key("BACK")
                time.sleep(5.1)
                verify_return("A.mp4")
                return
        wait_for(lambda: session("B.mp4", 3), "播放下一项 B")
        if case == "advance":
            wait_for(lambda: position(second) >= 8000, "末项实际播放并写入中途进度", timeout=16)
            wait_for(lambda: "B.mp4" not in shell("dumpsys", "media_session"), "末项自然结束", timeout=17)
            assert position(second) == 0, "末项未完播"
        else:
            key("MEDIA_STOP")
        verify_return("B.mp4")


cases = ["manual", "cancel", "advance", "undo", "seek", "stop"]
if args.variant == "modern":
    cases.extend(["mpv", "mdk"])
if not __debug__ or not set(args.cases).issubset(cases):
    parser.error(f"需要启用 Python 断言，可用场景 {cases}")
prepare()
for scenario in args.cases or cases:
    run(scenario)
    print("PASS", args.variant, scenario, flush=True)
