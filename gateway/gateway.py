"""沃莱 P3 体脂秤网关：常驻一台有蓝牙的主机（systemd 服务，或 Home Assistant 集成），有人上秤就经 BLE 读结果帧，算体成分，推给 Kinetrail。

只读不写：订阅 FFB2/FFB3 后秤自己推 A2 实时体重和 A7 结果（research/P3.md）。
时间用收到 A7 的时刻（秤的 RTC 不可信）。推不出去的写进本地队列，服务端给出结果才删。
日志只写计数和状态码，不写体重、阻抗（室友上秤也会被读到，服务端才判断是不是本人）。

配置全在环境变量（部署见 README.md）：
  KT_ORIGIN        Kinetrail 地址，如 https://kinetrail.example.com
  KT_SCALE_TOKEN   网关推送令牌（服务端存它的 SHA-256：SCALE_INGEST_TOKEN_SHA256）
  KT_SCALE_MAC     秤的蓝牙地址
  KT_HEIGHT_CM     身高（整数 cm）
  KT_BIRTH_DATE    出生日期 YYYY-MM-DD，按称重当天算整岁
  KT_SEX           1 男 / 0 女（WLA37 的编码）
  KT_QUEUE         待发队列文件，默认 /var/lib/kinetrail-gateway/queue.json；
                   同目录的 seen.json 记最近收过的 A7 的哈希（不存读数），重启后也不把秤重发的旧帧当新的

python3 gateway.py --check 用合成帧自检，不需要蓝牙。
"""
from __future__ import annotations

import asyncio
import datetime as dt
import hashlib
import http.client
import json
import logging
import os
import socket
import sys
import threading
import time
import urllib.error
import urllib.request
from collections import Counter, deque
from collections.abc import Mapping
from pathlib import Path

# 部署时 decode.py、wla37.py 和本文件放同一目录；在仓库里直接跑时去 research/p3 找。
sys.path.append(str(Path(__file__).resolve().parent.parent / "research" / "p3"))
import decode  # noqa: E402
import wla37  # noqa: E402

FFB2 = "0000ffb2-0000-1000-8000-00805f9b34fb"
FFB3 = "0000ffb3-0000-1000-8000-00805f9b34fb"
P3_ALGORITHM = 37          # A7 载荷 [5]：WLA 编号
RESULT_TIMEOUT_S = 60      # 连上之后等 A7 的时长：站稳、测阻抗要十来秒
# 收过的 A7 载荷只按数量淘汰、不按时间：帧里有秤自己的时间戳，新称重不会和旧帧相同；
# 按时间淘汰的话，秤每次连接都重发的旧帧过期后会被当成新的，网关拿着它断开、漏掉真正的新结果。
SEEN_LIMIT = 500
MAX_PER_REQUEST = 50
REJECTION_CODES = frozenset({
    "SCALE_FRAME_INVALID", "SCALE_VALUE_OUT_OF_RANGE", "SCALE_BEFORE_CUTOVER",
    "SCALE_FUTURE_TIME", "SCALE_METRICS_INCONSISTENT", "SCALE_DUPLICATE",
    "SCALE_NO_REFERENCE", "SCALE_WEIGHT_OUT_OF_WINDOW", "MEASUREMENT_DELETED",
})
# 按北京时间算称重当天的整岁（中国不用夏令时，固定 +8 就够，不依赖系统时区和 tzdata）
LOCAL_TZ = dt.timezone(dt.timedelta(hours=8))

log = logging.getLogger("gateway")


def age_on(birth: dt.date, day: dt.date) -> int:
    return day.year - birth.year - ((day.month, day.day) < (birth.month, birth.day))


def decode_result(payload: bytes) -> decode.Measurement | None:
    """按服务端的 A7 长度、阻抗尾部和体重范围筛选结果。"""
    if not 11 <= len(payload) <= 60 or payload[0] != decode.TYPE_RESULT:
        return None
    m = decode.decode(payload)
    if m is None or len(payload) > 11 + 2 * len(m.impedances_ohm) + 8:
        return None
    return m if 2 < m.weight_kg <= 400 else None


def measurement(payload: bytes, time_ms: int, height: int, birth: dt.date, sex: int) -> dict | None:
    """A7 载荷 -> 推送项。不是 A7 或读不出体重返回 None。

    体重和阻抗由服务端从 a7_hex 自己解，这里只附算法输入和 WLA37 的输出。
    阻抗过不了算法门限（没光脚、没握手柄）时只有 BMI。
    """
    m = decode_result(payload)
    if m is None:
        return None
    age = age_on(birth, dt.datetime.fromtimestamp(time_ms / 1000, LOCAL_TZ).date())
    metrics: dict[str, float] = {"bmi": wla37.ceil(m.weight_kg * 10000.0 / (height * height))}
    r = None
    if m.alg_type == P3_ALGORITHM and len(m.impedances_ohm) == 10:
        r = wla37.calc(m.weight_kg, height, sex, age, 0, m.impedances_ohm)
    if r is not None:
        metrics.update({
            "body_fat_pct": r.body_fat_percent,
            "muscle_pct": r.muscle_percent,
            "subcutaneous_fat_pct": r.subcutaneous_fat_percent,
            "visceral_fat_index": r.visceral_fat,
            "bone_mass_kg": r.bone_mass_kg,
            "body_water_pct": r.body_water_percent,
            "protein_pct": r.protein_percent,
            "skeletal_muscle_pct": r.skeletal_muscle_percent,
            "bmr_kcal": float(r.bmr_kcal),
            "body_age": float(r.metabolic_age),
            "body_score": r.body_score,
        })
    return {
        "time_ms": time_ms,
        "a7_hex": payload.hex(),
        "algorithm": "WLA37",
        "inputs": {"height_cm": height, "age": age, "sex": sex, "people_type": 0},
        # WLA37 在 float32 里舍入到一位小数（22.899999618530273 就是显示的 22.9），按一位小数还原
        "metrics": {k: round(v, 1) for k, v in metrics.items()},
    }


def load_json(path: Path, default):
    try:
        return json.loads(path.read_text("utf-8"))
    except FileNotFoundError:
        return default


def save_json(path: Path, data) -> None:
    """先写临时文件再改名，写到一半断电也不会留下半份。"""
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data), "utf-8")
    os.chmod(tmp, 0o600)
    tmp.replace(path)


def fingerprint(payload: bytes) -> str:
    """只存哈希：seen.json 会长期留着，别让它变成一份室友体重的记录。"""
    return hashlib.sha256(payload).hexdigest()[:32]


def remember(seen: list[str], digest: str) -> list[str]:
    return [h for h in seen if h != digest][-(SEEN_LIMIT - 1):] + [digest]


class Queue:
    """推送线程与采集线程共用一把锁，串行更新待发文件。"""

    def __init__(self, path: Path):
        self.path = path
        self.items: list[dict] = load_json(path, [])
        self.lock = threading.Lock()
        self.closed = False

    def recover_seen(self) -> list[str]:
        """启动推送前补齐上次入队后未能持久化的帧哈希。"""
        path = self.path.with_name("seen.json")
        seen = load_json(path, [])
        updated = seen
        for item in self.items[-SEEN_LIMIT:]:
            updated = remember(updated, fingerprint(bytes.fromhex(item["a7_hex"])))
        if updated != seen:
            save_json(path, updated)
        return updated

    def enqueue(self, item: dict, seen: list[str]) -> list[str]:
        updated = remember(seen, fingerprint(bytes.fromhex(item["a7_hex"])))
        with self.lock:
            if self.closed:
                raise RuntimeError("queue closed")
            # 待发项写入后才能记为已见，两次写入间不允许推送线程移除新记录。
            # 写入中断时保持关闭，旧请求的回执不能再修改磁盘，重启后由 recover_seen 接管。
            self.closed = True
            pending = [*self.items, item]
            save_json(self.path, pending)
            self.items = pending
            save_json(self.path.with_name("seen.json"), updated)
            self.closed = False
        return updated

    def head(self, count: int) -> list[dict]:
        with self.lock:
            return [] if self.closed else self.items[:count]

    def close(self) -> None:
        """等当前文件写入完成，再禁止旧实例处理迟到的网络回执。"""
        with self.lock:
            self.closed = True

    def defer_first(self) -> None:
        with self.lock:
            if self.closed or len(self.items) <= 1:
                return
            pending = self.items[1:] + self.items[:1]
            save_json(self.path, pending)
            self.items = pending

    def drop_first(self, count: int) -> bool:
        # 按位置删刚发出去的那一批：不同称重可能同一毫秒（时钟回拨），按时间删会连没发的一起删掉
        with self.lock:
            if self.closed:
                return False
            pending = self.items[count:]
            save_json(self.path, pending)
            self.items = pending
            return True


def ipv4_first(infos: list) -> list:
    return sorted(infos, key=lambda info: info[0] != socket.AF_INET)


def connect_ipv4_first(address, timeout=None, source_address=None, *_args):
    """宿舍网络发了 IPv6 路由却不通。socket.create_connection 按解析顺序逐个试、每个地址等满超时，
    先撞上两个 IPv6 地址，推送就晚一分钟。先试 IPv4，全失败再试 IPv6。"""
    host, port = address
    error: OSError = OSError(f"no address for {host}")
    for family, kind, proto, _, addr in ipv4_first(socket.getaddrinfo(host, port, 0, socket.SOCK_STREAM)):
        sock = socket.socket(family, kind, proto)
        try:
            if isinstance(timeout, (int, float)):
                sock.settimeout(timeout)
            if source_address:
                sock.bind(source_address)
            sock.connect(addr)
            return sock
        except OSError as e:
            error = e
            sock.close()
    raise error


class _HTTPSConnection(http.client.HTTPSConnection):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self._create_connection = connect_ipv4_first


class _HTTPSHandler(urllib.request.HTTPSHandler):
    def https_open(self, req):
        return self.do_open(_HTTPSConnection, req, context=self._context)


OPENER = urllib.request.build_opener(_HTTPSHandler())


def post(origin: str, token: str, items: list[dict]) -> tuple[int, dict]:
    body = json.dumps({"schema_version": "1", "measurements": items}).encode()
    req = urllib.request.Request(
        f"{origin}/ingest/scale", data=body, method="POST",
        headers={"authorization": f"Bearer {token}", "content-type": "application/json",
                 "user-agent": "KinetrailGateway/1"},
    )
    try:
        with OPENER.open(req, timeout=15) as resp:
            return resp.status, json.loads(resp.read() or b"{}")
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read() or b"{}")
        except ValueError:
            return e.code, {}


def complete_receipt(batch: list[dict], result: object) -> bool:
    if not isinstance(result, dict):
        return False
    accepted, unchanged, rejected = (result.get(k) for k in ("accepted", "unchanged", "rejected"))
    if any(type(n) is not int or n < 0 for n in (accepted, unchanged)):
        return False
    if not isinstance(rejected, list) or accepted + unchanged + len(rejected) != len(batch):
        return False
    remaining = Counter(item["time_ms"] for item in batch)
    for row in rejected:
        if not isinstance(row, dict) or type(row.get("time_ms")) is not int:
            return False
        code = row.get("code")
        if not isinstance(code, str) or code not in REJECTION_CODES:
            return False
        stamp = row["time_ms"]
        if remaining[stamp] == 0:
            return False
        remaining[stamp] -= 1
    return True


def acknowledge(queue: Queue, batch: list[dict], result: dict) -> bool:
    if not complete_receipt(batch, result):
        log.warning("incomplete push receipt, %d pending", len(queue.items))
        return False
    codes = sorted({r["code"] for r in result["rejected"]})
    log.info("pushed %d: accepted=%s unchanged=%s rejected=%s",
             len(batch), result["accepted"], result["unchanged"], codes or "none")
    return queue.drop_first(len(batch))


def handle_failure(queue: Queue, batch: list[dict], status: int, result: object) -> list[int] | None:
    error = result.get("error") if isinstance(result, dict) else None
    if (status, error) not in ((400, "invalid_payload"), (413, "payload_too_large")):
        reason = f" {error}" if status == 503 and error in ("not_configured", "busy") else ""
        log.warning("push failed: HTTP %d%s, %d pending", status, reason, len(queue.items))
        return None
    if len(batch) > 1:
        middle = len(batch) // 2
        return [middle, len(batch) - middle]
    queue.defer_first()
    log.warning("single measurement deferred: HTTP %d, %d pending", status, len(queue.items))
    return []


def flush(queue: Queue, origin: str, token: str) -> None:
    """只处理本轮开始时的记录。异常单项移至队尾，下一轮再试。"""
    remaining = len(queue.items)
    sizes = deque()
    while remaining:
        size = sizes.popleft() if sizes else min(remaining, MAX_PER_REQUEST)
        batch = queue.head(size)
        if not batch:
            return
        try:
            status, result = post(origin, token, batch)
        except (urllib.error.URLError, OSError, ValueError) as e:
            log.warning("push failed: %s, %d pending", type(e).__name__, len(queue.items))
            return
        if status == 200:
            if not acknowledge(queue, batch, result):
                return
        else:
            split = handle_failure(queue, batch, status, result)
            if split is None:
                return
            if split:
                sizes.extendleft(reversed(split))
                continue
        remaining -= len(batch)


class ResultReader:
    def __init__(self, known: set[str]):
        self.known = known
        self.received: tuple[bytes, int] | None = None
        self.ready = asyncio.Event()
        self.seen: Counter[str] = Counter()

    def on_frame(self, _char, data: bytearray) -> None:
        if self.ready.is_set():
            return
        received_ms = time.time_ns() // 1_000_000
        payload = decode.frame_payload(bytes(data))
        if payload is None:
            self.seen[f"bad/{len(data)}"] += 1
        elif payload[0] == decode.TYPE_RESULT:
            if decode_result(payload) is None:
                self.seen["a7/invalid"] += 1
            elif fingerprint(payload) in self.known:
                self.seen["a7/repeat"] += 1
            else:
                self.received = payload, received_ms
                self.ready.set()
        elif payload[0] != decode.TYPE_WEIGHT:
            self.seen[f"{payload[0]:02x}/{len(payload)}"] += 1


async def read_result(device, reader: ResultReader) -> None:
    """订阅两个特征，收到首个有效且未见过的 A7 后断开。"""
    from bleak import BleakClient

    async with BleakClient(device, timeout=20.0) as client:
        for uuid in (FFB2, FFB3):
            if reader.ready.is_set():
                break
            await client.start_notify(uuid, reader.on_frame)
        try:
            await asyncio.wait_for(reader.ready.wait(), RESULT_TIMEOUT_S)
        except asyncio.TimeoutError:
            return
        finally:
            if reader.seen:
                log.info("other frames: %s", dict(reader.seen))


async def pusher(queue: Queue, origin: str, token: str, wake: asyncio.Event) -> None:
    """推送单独在线程里跑：断网时一次推送要卡上几十秒，不能挡住蓝牙扫描（那段时间有人上秤就收不到了）。
    有新称重立刻推；推不出去的每分钟重试一次。"""
    while True:
        wake.clear()
        try:
            await asyncio.to_thread(flush, queue, origin, token)
        except Exception as e:  # 服务端回了意料之外的东西：记一行，下一轮再试，推送线程不能死
            log.warning("push crashed: %s, %d pending", type(e).__name__, len(queue.items))
        try:
            await asyncio.wait_for(wake.wait(), 60)
        except asyncio.TimeoutError:
            pass


async def run(env: Mapping[str, str] = os.environ) -> None:
    """env 默认读环境变量；Home Assistant 集成（homeassistant/）从 YAML 配置传进来。
    文件读写都放进线程：在 HA 的事件循环里直接 open 会被当成阻塞调用。"""
    from bleak import BleakScanner

    origin = env["KT_ORIGIN"].rstrip("/")
    token = env["KT_SCALE_TOKEN"]
    mac = env["KT_SCALE_MAC"]
    height = int(env["KT_HEIGHT_CM"])
    birth = dt.date.fromisoformat(env["KT_BIRTH_DATE"])
    sex = int(env["KT_SEX"])
    queue = await asyncio.to_thread(Queue, Path(env.get("KT_QUEUE", "/var/lib/kinetrail-gateway/queue.json")))
    seen = await asyncio.to_thread(queue.recover_seen)
    log.info("started, %d pending", len(queue.items))
    wake = asyncio.Event()
    push_task = asyncio.create_task(pusher(queue, origin, token, wake))

    try:
        while True:
            if push_task.done():  # pusher 自己兜住了所有异常，走到这里说明出了想不到的事：退出让 systemd 或 HA 集成重启
                raise RuntimeError("pusher stopped")
            device = await BleakScanner.find_device_by_address(mac, timeout=60.0)
            if device is None:
                # HA 的蓝牙包装类找不到设备时立刻返回、不等满 timeout；不歇一下就是个不让出的死循环，会卡死 HA 的事件循环
                await asyncio.sleep(1)
                continue
            # 已经收到的结果独立于后续订阅和断开连接的成败。
            reader = ResultReader(set(seen))
            try:
                await read_result(device, reader)
            except Exception as e:
                log.warning("read failed: %s", type(e).__name__)
                if reader.received is None:
                    await asyncio.sleep(5)
                    continue
            if reader.received is None:
                log.info("connected but no result frame")
                continue
            payload, received_ms = reader.received
            item = measurement(payload, received_ms, height, birth, sex)
            if item is None:
                log.warning("unreadable result frame (%d bytes)", len(payload))
                continue
            seen = await asyncio.to_thread(queue.enqueue, item, seen)
            wake.set()
            log.info("measured, %d pending", len(queue.items))
            # 秤出结果后还会亮一阵、继续广播；歇一会儿再扫，免得反复连它（BlueZ 在设备停播约 30 秒后才从缓存里清掉）
            await asyncio.sleep(60)
    finally:
        # 取消 asyncio 任务不会终止已经发出的线程请求。重启前先收回旧队列的写入权。
        await asyncio.to_thread(queue.close)
        push_task.cancel()
        await asyncio.gather(push_task, return_exceptions=True)


def _self_check() -> None:
    """合成帧（decode.py 自检用的那帧，不是真人读数）。推送项必须与服务端测试共用的夹具逐字相同。"""
    frame = bytes.fromhex("00001f00a76a00000025011170000a012c0bb80bb80af00af000fa0af00af009c409c411")
    payload = decode.frame_payload(frame)
    assert payload is not None
    birth = dt.date(1990, 6, 15)
    assert age_on(birth, dt.date(2026, 6, 14)) == 35 and age_on(birth, dt.date(2026, 6, 15)) == 36
    item = measurement(payload, 1789948800000, 175, birth, 1)  # 2026-09-21T08:00:00+08:00
    fixture = Path(__file__).resolve().parent.parent / "tests" / "fixtures" / "gateway-measurement.json"
    if fixture.exists():
        assert item == json.loads(fixture.read_text("utf-8")), item
    # 阻抗全零（没光脚）：算法门限不过，只剩 BMI
    bare = payload[:11] + bytes(20) + payload[31:]
    assert set(measurement(bare, 1789948800000, 175, birth, 1)["metrics"]) == {"bmi"}
    # 队列：写入、改名；只删发出去的那几项，同一毫秒的另一次称重留着
    import tempfile
    with tempfile.TemporaryDirectory() as d:
        q = Queue(Path(d) / "q.json")
        seen = q.enqueue(item, [])
        q.enqueue({**item, "a7_hex": bare.hex()}, seen)
        assert len(Queue(Path(d) / "q.json").items) == 2
        q.drop_first(1)
        assert [i["a7_hex"] for i in Queue(Path(d) / "q.json").items] == [bare.hex()]
    # 连接先试 IPv4，同一族内保持解析顺序
    infos = [(socket.AF_INET6, 0, 0, "", "a"), (socket.AF_INET, 0, 0, "", "b"),
             (socket.AF_INET6, 0, 0, "", "c"), (socket.AF_INET, 0, 0, "", "d")]
    assert [i[4] for i in ipv4_first(infos)] == ["b", "d", "a", "c"]
    # 收过的帧只按数量淘汰；重复的挪到最新，不占两格
    many = [f"{i:02x}" for i in range(SEEN_LIMIT)]
    kept = remember(many, "new")
    assert len(kept) == SEEN_LIMIT and kept[0] == "01" and kept[-1] == "new"
    assert remember(["a", "b"], "a") == ["b", "a"]
    # 连接里先来一帧见过的旧结果、再来新结果：拿新的
    asyncio.run(_check_read_result(payload, bare))
    print("ok")


async def _check_read_result(old: bytes, new: bytes) -> None:
    """校验和正确的截断帧和旧帧均不能提前结束本次读取。"""
    def framed(p: bytes) -> bytes:
        return bytes([0]) + len(p).to_bytes(2, "big") + bytes([0]) + p + bytes([sum(p) & 0x1F])

    reader = ResultReader({fingerprint(old)})
    reader.on_frame(None, bytearray(framed(old[:30])))
    reader.on_frame(None, bytearray(framed(old)))
    assert not reader.ready.is_set() and reader.received is None
    assert reader.seen == {"a7/invalid": 1, "a7/repeat": 1}
    before = time.time_ns() // 1_000_000
    reader.on_frame(None, bytearray(framed(new)))
    after = time.time_ns() // 1_000_000
    reader.on_frame(None, bytearray(framed(new[:31] + bytes(4))))
    assert reader.ready.is_set() and reader.received is not None
    payload, received_ms = reader.received
    assert payload == new and before <= received_ms <= after


if __name__ == "__main__":
    if sys.argv[1:] == ["--check"]:
        _self_check()
    else:
        logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
        asyncio.run(run())
