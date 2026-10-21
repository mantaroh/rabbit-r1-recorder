"""User configuration; credential material is protected by Windows DPAPI."""
import base64
import ctypes
from ctypes import wintypes
import json
import os
import re
from pathlib import Path
from urllib.parse import urlparse
import uuid


def data_dir():
    return Path(os.environ.get("LOCALAPPDATA", Path.home())) / "LifelogScreenshot"


class Blob(ctypes.Structure):
    _fields_ = [("size", wintypes.DWORD), ("data", ctypes.POINTER(ctypes.c_ubyte))]


def protect(value: bytes, decrypt=False) -> bytes:
    buffer = (ctypes.c_ubyte * len(value)).from_buffer_copy(value)
    source, target = Blob(len(value), buffer), Blob()
    dll = ctypes.WinDLL("crypt32", use_last_error=True)
    function = dll.CryptUnprotectData if decrypt else dll.CryptProtectData
    function.argtypes = [ctypes.POINTER(Blob), ctypes.c_void_p, ctypes.c_void_p,
                         ctypes.c_void_p, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(Blob)]
    function.restype = wintypes.BOOL
    if not function(ctypes.byref(source), None, None, None, None, 1, ctypes.byref(target)):
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        return ctypes.string_at(target.data, target.size)
    finally:
        free = ctypes.WinDLL("kernel32").LocalFree
        free.argtypes = [ctypes.c_void_p]
        free.restype = ctypes.c_void_p
        free(target.data)


MEETING_DEFAULTS = dict(meeting_enabled=False, meeting_threshold=500, meeting_window=45, meeting_need=30,
                        meeting_quiet=180, meeting_ask_timeout=60)
# (minimum, maximum) seconds or RMS; meeting_need is also capped by the window.
MEETING_LIMITS = dict(meeting_threshold=(1, 32767), meeting_window=(10, 600), meeting_need=(1, 600),
                      meeting_quiet=(30, 3600), meeting_ask_timeout=(10, 600))
MEETING_LABELS = dict(meeting_threshold="声ありのしきい値", meeting_window="会議開始の判定窓（秒）",
                      meeting_need="会議開始の声ありの秒数", meeting_quiet="会議終了の無音（秒）",
                      meeting_ask_timeout="確認の待ち時間（秒）")


def defaults():
    return dict(endpoint="https://lifelog.mantaroh.org", interval_seconds=60,
                device_id="pc-" + uuid.uuid4().hex[:16], access_id="", access_secret="", token="", masked_apps=[],
                **MEETING_DEFAULTS)


def validate(config):
    url = urlparse(config["endpoint"])
    local = url.hostname in ("localhost", "127.0.0.1", "::1")
    if not url.hostname or url.username or url.password or url.query or url.fragment or url.path not in ("", "/"):
        raise ValueError("接続先はパスを含まないURLを指定してください")
    if url.scheme != "https" and not (local and url.scheme == "http"):
        raise ValueError("接続先にはHTTPSが必要です（localhostを除く）")
    interval = config["interval_seconds"]
    if isinstance(interval, bool) or not isinstance(interval, int) or not 5 <= interval <= 3600:
        raise ValueError("撮影間隔は5〜3600秒の整数です")
    apps = config["masked_apps"]
    name = r'[^\\/:*?"<>|]+\.exe'
    if not isinstance(apps, list) or not all(isinstance(a, str) and re.fullmatch(rf'(?:[A-Za-z]:[\\/](?:[^\\/:*?"<>|]+[\\/])*)?{name}', a, re.I) for a in apps):
        raise ValueError("黒く塗るアプリは「KeePassXC.exe」のようなexe名か、「C:\\Program Files\\...\\KeePassXC.exe」のようなフルパスを1行に1つ書いてください")
    if not isinstance(config["meeting_enabled"], bool):
        raise ValueError("会議の自動録音はオンかオフで指定してください")
    for key, (low, high) in MEETING_LIMITS.items():
        value = config[key]
        if isinstance(value, bool) or not isinstance(value, int) or not low <= value <= high:
            raise ValueError(f"{MEETING_LABELS[key]}は{low}〜{high}の整数です")
    if config["meeting_need"] > config["meeting_window"]:
        raise ValueError("会議開始の声ありの秒数は、判定窓の秒数以下にしてください")
    if not config["token"] or any(c in config["token"] for c in "\r\n"):
        raise ValueError("取り込みトークンを指定してください")
    if not local and (not config["access_id"] or not config["access_secret"]):
        raise ValueError("Cloudflare AccessのIDとSecretを指定してください")


def save(config, directory=None):
    validate(config)
    directory = directory or data_dir()
    directory.mkdir(parents=True, exist_ok=True)
    public = {k: v for k, v in config.items() if k not in ("access_id", "access_secret", "token")}
    secrets = {k: config[k] for k in ("access_id", "access_secret", "token")}
    public["credentials"] = base64.b64encode(protect(json.dumps(secrets).encode())).decode()
    temporary = directory / "config.tmp"
    temporary.write_text(json.dumps(public, ensure_ascii=False, indent=2), encoding="utf-8")
    os.replace(temporary, directory / "config.json")


def load(directory=None):
    path = (directory or data_dir()) / "config.json"
    if not path.exists():
        return defaults()
    config = json.loads(path.read_text(encoding="utf-8"))
    config.update(json.loads(protect(base64.b64decode(config.pop("credentials")), decrypt=True)))
    config.setdefault("masked_apps", [])  # saved before app masking existed
    for key, value in MEETING_DEFAULTS.items():  # saved before meeting audio existed
        config.setdefault(key, value)
    validate(config)
    return config
