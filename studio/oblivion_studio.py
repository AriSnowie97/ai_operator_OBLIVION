#!/usr/bin/env python3
"""
OBLIVION Cinema Studio — локальное приложение-видеоредактор для мода «ИИ Оператор OBLIVION».

Возможности:
  - Прямое управление повтором в Minecraft (порт 127.0.0.1:28420) без облака и лагов
  - Просмотр и запуск .aiorec повторов + рендер в OBS Studio в один клик
  - Переключение установленных шейдеров Iris прямо в редакторе
  - Режимы камеры: Облёт любого игрока + Keyframes Catmull-Rom сплайн
  - Визуальный таймлайн титров/текста поверх видео и полосы 21:9 (Letterbox)
  - Встроенный плеер готовых видеозаписей OBS из папки Videos
"""

from __future__ import annotations

import json
import mimetypes
import os
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

STUDIO_DIR = Path(__file__).resolve().parent
PROJECTS_DIR = STUDIO_DIR / "projects"
PROJECTS_DIR.mkdir(parents=True, exist_ok=True)

STUDIO_HOST = "127.0.0.1"
STUDIO_PORT = int(os.environ.get("OBLIVION_STUDIO_PORT", "8765"))
MC_BRIDGE_URL = os.environ.get("OBLIVION_MC_BRIDGE", "http://127.0.0.1:28420")

# Авто-поиск инстанса OBVILION и папки видео OBS
HOME = Path.home()
CANDIDATE_MC_DIRS = [
    HOME / ".minecraftx" / "instances" / "OBVILION",
    HOME / ".minecraftx" / "instances" / "OBLIVION",
    HOME / "AppData" / "Roaming" / ".minecraft",
]
MC_DIR = next((d for d in CANDIDATE_MC_DIRS if d.is_dir()), CANDIDATE_MC_DIRS[0])
REPLAYS_DIR = MC_DIR / "aioperator-replays"
SHADERS_DIR = MC_DIR / "shaderpacks"
VIDEOS_DIR = HOME / "Videos"


def scan_replays() -> list[dict]:
    if not REPLAYS_DIR.is_dir():
        return []
    items = []
    for p in REPLAYS_DIR.glob("*.aiorec"):
        try:
            st = p.stat()
            items.append({
                "name": p.name,
                "size_bytes": st.st_size,
                "modified_ms": int(st.st_mtime * 1000),
            })
        except OSError:
            pass
    items.sort(key=lambda x: x["modified_ms"], reverse=True)
    return items


def scan_shaders() -> list[str]:
    if not SHADERS_DIR.is_dir():
        return []
    packs = []
    for p in SHADERS_DIR.iterdir():
        if p.name.startswith(".") or p.name.endswith(".txt"):
            continue
        if p.is_dir() or p.suffix.lower() == ".zip":
            packs.append(p.name)
    packs.sort(key=str.lower)
    return packs


def scan_videos() -> list[dict]:
    if not VIDEOS_DIR.is_dir():
        return []
    exts = {".mp4", ".mkv", ".mov", ".webm"}
    vids = []
    for p in VIDEOS_DIR.iterdir():
        if p.is_file() and p.suffix.lower() in exts:
            try:
                st = p.stat()
                vids.append({
                    "name": p.name,
                    "size_bytes": st.st_size,
                    "modified_ms": int(st.st_mtime * 1000),
                    "streamable": p.suffix.lower() in {".mp4", ".webm"},
                })
            except OSError:
                pass
    vids.sort(key=lambda x: x["modified_ms"], reverse=True)
    return vids[:25]


def proxy_to_mc(path: str, method: str = "GET", body: bytes | None = None) -> tuple[int, bytes]:
    url = f"{MC_BRIDGE_URL}{path}"
    req = urllib.request.Request(url, data=body, method=method)
    if body is not None:
        req.add_header("Content-Type", "application/json; charset=utf-8")
    try:
        with urllib.request.urlopen(req, timeout=2.5) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()
    except Exception as e:
        payload = json.dumps({
            "connected": False,
            "ok": False,
            "error": f"Minecraft не отвечает на {MC_BRIDGE_URL}: {e}",
        }).encode("utf-8")
        return 503, payload


def safe_project_path(replay_name: str) -> Path:
    clean = "".join(c if (c.isalnum() or c in "._-") else "_" for c in replay_name)[:120]
    if not clean:
        clean = "default"
    return PROJECTS_DIR / f"{clean}.json"


class StudioHandler(BaseHTTPRequestHandler):
    def log_message(self, fmt: str, *args) -> None:
        # Тихие логи в консоли
        pass

    def _send_json(self, status: int, data: dict | list) -> None:
        raw = json.dumps(data, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

    def _read_body(self) -> bytes:
        length = int(self.headers.get("Content-Length", "0") or "0")
        return self.rfile.read(length) if length > 0 else b"{}"

    def do_GET(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path

        if path in ("/", "/index.html"):
            html_path = STUDIO_DIR / "index.html"
            raw = html_path.read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)
            return

        if path == "/api/local":
            self._send_json(200, {
                "mc_dir": str(MC_DIR),
                "videos_dir": str(VIDEOS_DIR),
                "replays": scan_replays(),
                "shaders": scan_shaders(),
                "videos": scan_videos(),
            })
            return

        if path == "/api/projects/load":
            qs = urllib.parse.parse_qs(parsed.query)
            replay = (qs.get("replay") or ["default"])[0]
            p = safe_project_path(replay)
            if p.is_file():
                try:
                    self._send_json(200, {"ok": True, "project": json.loads(p.read_text(encoding="utf-8"))})
                    return
                except Exception:
                    pass
            self._send_json(200, {"ok": False, "project": None})
            return

        if path.startswith("/api/video/"):
            fname = urllib.parse.unquote(path[len("/api/video/"):])
            if "/" in fname or "\\" in fname or ".." in fname:
                self.send_error(403)
                return
            vpath = VIDEOS_DIR / fname
            if not vpath.is_file():
                self.send_error(404)
                return
            self._stream_video(vpath)
            return

        if path.startswith("/mc/"):
            mc_path = "/api/" + path[len("/mc/"):]
            status, raw = proxy_to_mc(mc_path, "GET")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(raw)
            return

        self.send_error(404)

    def do_POST(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        body = self._read_body()

        if path.startswith("/mc/"):
            mc_path = "/api/" + path[len("/mc/"):]
            status, raw = proxy_to_mc(mc_path, "POST", body)
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)
            return

        if path == "/api/projects/save":
            try:
                obj = json.loads(body.decode("utf-8"))
                replay = str(obj.get("replay") or "default")
                p = safe_project_path(replay)
                p.write_text(json.dumps(obj, ensure_ascii=False, indent=2), encoding="utf-8")
                self._send_json(200, {"ok": True, "path": str(p)})
            except Exception as e:
                self._send_json(400, {"ok": False, "error": str(e)})
            return

        if path == "/api/open_videos_folder":
            try:
                if VIDEOS_DIR.is_dir():
                    os.startfile(str(VIDEOS_DIR))  # type: ignore[attr-defined]
                self._send_json(200, {"ok": True})
            except Exception as e:
                self._send_json(500, {"ok": False, "error": str(e)})
            return

        self.send_error(404)

    def _stream_video(self, vpath: Path) -> None:
        size = vpath.stat().st_size
        ctype = mimetypes.guess_type(str(vpath))[0] or "application/octet-stream"
        range_hdr = self.headers.get("Range")
        start, end = 0, size - 1
        status = 200
        if range_hdr and range_hdr.startswith("bytes="):
            parts = range_hdr[6:].split("-", 1)
            if parts[0].isdigit():
                start = int(parts[0])
            if len(parts) > 1 and parts[1].isdigit():
                end = min(size - 1, int(parts[1]))
            status = 206

        length = max(0, end - start + 1)
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        if status == 206:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()

        with vpath.open("rb") as f:
            f.seek(start)
            remaining = length
            while remaining > 0:
                chunk = f.read(min(65536, remaining))
                if not chunk:
                    break
                try:
                    self.wfile.write(chunk)
                except BrokenPipeError:
                    break
                remaining -= len(chunk)


def open_app_window(url: str) -> None:
    """Открывает OBLIVION Cinema Studio в отдельном окне приложения (без вкладок браузера)."""
    time.sleep(0.5)
    candidates = [
        Path(r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe"),
        Path(r"C:\Program Files\Microsoft\Edge\Application\msedge.exe"),
        Path(r"C:\Program Files\Google\Chrome\Application\chrome.exe"),
        Path(r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe"),
    ]
    for exe in candidates:
        if exe.is_file():
            try:
                subprocess.Popen(
                    [str(exe), f"--app={url}", "--window-size=1420,880"],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                )
                return
            except Exception:
                pass
    try:
        import webbrowser
        webbrowser.open(url)
    except Exception:
        pass


def main() -> None:
    no_open = "--no-open" in sys.argv
    url = f"http://{STUDIO_HOST}:{STUDIO_PORT}"
    server = ThreadingHTTPServer((STUDIO_HOST, STUDIO_PORT), StudioHandler)
    print(f"[OBLIVION Cinema Studio] Запущен на {url}")
    print(f"[OBLIVION Cinema Studio] Папка повторов: {REPLAYS_DIR}")
    print(f"[OBLIVION Cinema Studio] Мост Minecraft: {MC_BRIDGE_URL}")
    if not no_open:
        threading.Thread(target=open_app_window, args=(url,), daemon=True).start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n[OBLIVION Cinema Studio] Остановлен.")
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
