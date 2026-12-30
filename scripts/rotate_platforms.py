# -*- coding: utf-8 -*-
"""多平台轮流投递脚本：按顺序依次启动各平台任务，等它跑完再切下一个，循环往复。

前置：后端已启动（http://127.0.0.1:9527），各平台已登录。
停止：在脚本同目录创建 rotate.stop 文件。
说明：平台顺序可在 PLATFORMS 中调整；51job 每日附件简历上传有上限（约 10 次），
     同一类方向的岗位会复用已上传的同方向简历，避免重复占用上传次数。
"""
import json
import os
import time
import datetime
import urllib.request

BASE = "http://127.0.0.1:9527"
PLATFORMS = ["51job", "boss", "ganji", "yjs", "zhilian", "liepin"]
STOP_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "rotate.stop")
LOG_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "rotate_platforms.log")
ROUND_SLEEP = 300  # 每轮之间休息 5 分钟
POLL_INTERVAL = 10

def log(msg):
    line = "[%s] %s" % (datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"), msg)
    print(line, flush=True)
    try:
        with open(LOG_FILE, "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except Exception:
        pass


def http_json(url, method="GET"):
    req = urllib.request.Request(url, method=method)
    if method == "POST":
        req.add_header("Content-Length", "0")
        req.data = b""
    with urllib.request.urlopen(req, timeout=20) as r:
        raw = r.read().decode("utf-8", errors="replace")
    return json.loads(raw)


def status(p):
    return http_json(BASE + "/api/%s/status" % p)


def health_ok():
    try:
        r = http_json(BASE + "/api/health")
        return r.get("status") == "UP"
    except Exception:
        return False


def stop_requested():
    return os.path.exists(STOP_FILE)


def wait_until_idle(p, max_hours=8):
    """轮询平台状态直到它不在运行；服务短暂不可达时继续重试。"""
    deadline = time.time() + max_hours * 3600
    while time.time() < deadline:
        if stop_requested():
            return "stop"
        try:
            s = status(p)
            if not s.get("isRunning"):
                return "idle"
        except Exception:
            pass
        time.sleep(POLL_INTERVAL)
    return "timeout"


def wait_until_started(p, max_wait=60):
    """POST /start 之后 isRunning 可能延迟置位，必须确认它真的开始跑再进入等待结束。"""
    deadline = time.time() + max_wait
    while time.time() < deadline:
        if stop_requested():
            return False
        try:
            if status(p).get("isRunning"):
                return True
        except Exception:
            pass
        time.sleep(2)
    return False


def all_platforms_idle():
    for q in PLATFORMS:
        try:
            if status(q).get("isRunning"):
                return False
        except Exception:
            return False
    return True


def main():
    log("===== 多平台轮流投递已启动：顺序 = %s，轮间休息 %ds =====" % (" -> ".join(PLATFORMS), ROUND_SLEEP))
    round_no = 0
    while True:
        if stop_requested():
            log("检测到 rotate.stop，已退出")
            return
        if not health_ok():
            log("服务未就绪，15 秒后重试")
            time.sleep(15)
            continue
        round_no += 1
        log("===== 第 %d 轮开始 =====" % round_no)
        for p in PLATFORMS:
            if stop_requested():
                log("检测到 rotate.stop，已退出")
                return
            # 确保其它平台已全部停下，避免多平台并发
            waited = 0
            while not all_platforms_idle():
                if stop_requested():
                    log("检测到 rotate.stop，已退出")
                    return
                if waited == 0:
                    log("其它平台仍有任务在运行，等待全部空闲后再启动 %s" % p)
                if waited > 0 and waited % 120 == 0:
                    log("仍在等待其它平台任务结束（已等待 %d 秒），不并发启动 %s" % (waited, p))
                time.sleep(10)
                waited += 10
            try:
                s = status(p)
            except Exception as e:
                log("%s 状态读取失败：%s；跳过本次" % (p, e))
                time.sleep(10)
                continue
            if s.get("isRunning"):
                log("%s 仍在运行，等待它结束" % p)
                wait_until_idle(p)
                continue
            if p == "boss" and datetime.datetime.now() < BOSS_RESUME_AT:
                log("boss 处于风控限制期（至 2026-12-23 13:02），本轮跳过")
                continue
            if p == "51job" and datetime.datetime.now() < JOB51_UPLOAD_RESUME_AT:
                log("51job 今日附件简历上传已达上限（10 份/天），本轮跳过")
                continue
            if not s.get("isLoggedIn", True):
                log("%s 未登录，跳过（请扫码登录后再跑）" % p)
                continue
            try:
                r = http_json(BASE + "/api/%s/start" % p, "POST")
            except Exception as e:
                log("%s 启动失败：%s" % (p, e))
                time.sleep(10)
                continue
            log("%s 已启动：%s" % (p, r.get("message", r)))
            if not wait_until_started(p):
                log("%s 在 %ds 内未检测到 isRunning=true（可能未真正启动或瞬间结束）" % (p, 60))
            res = wait_until_idle(p)
            log("%s 本轮结束（%s）" % (p, res))
            time.sleep(10)
        # 轮间休息，分段检查停止标记
        log("第 %d 轮全部平台结束，休息 %d 秒" % (round_no, ROUND_SLEEP))
        deadline = time.time() + ROUND_SLEEP
        while time.time() < deadline:
            if stop_requested():
                log("检测到 rotate.stop，已退出")
                return
            time.sleep(5)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        log("收到中断信号，退出")

