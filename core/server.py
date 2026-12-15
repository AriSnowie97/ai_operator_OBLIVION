import os
import re
import json
import time
import hmac
import math
import asyncio
from contextlib import asynccontextmanager
from typing import Dict, Any, Optional
from pathlib import Path

from fastapi import FastAPI, WebSocket, WebSocketDisconnect, HTTPException, Query, Body, Header, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.middleware.trustedhost import TrustedHostMiddleware
from fastapi.staticfiles import StaticFiles
from fastapi.responses import FileResponse, JSONResponse

from core.config import config, _running_in_container
from core.models import UserRole, CameraStatus
from core.camera_controller import camera_controller
from core.policy_engine import policy_engine
from core.audit_logger import audit_logger
from core.obs_client import obs_client
from core.ai_agent import ai_director

WEB_DIR = Path(__file__).resolve().parent.parent / "web"

@asynccontextmanager
async def lifespan(app: FastAPI):
    await audit_logger.init_db()
    await audit_logger.prune_old_logs(days_retention=7)
    obs_client.start_background_loop()
    print(f"[Core Server] Initialized database, OBS client loop, and loaded {len(config.presets)} presets, {len(config.blacklist_zones)} blacklist zones.")
    yield
    obs_client.close()
    print("[Core Server] Shutting down.")

app = FastAPI(
    title="Minecraft AI Camera Operator Core",
    version="1.0.0",
    lifespan=lifespan
)

_cors_origins = [o.strip() for o in os.getenv("ALLOWED_ORIGINS", "").split(",") if o.strip()]
app.add_middleware(
    CORSMiddleware,
    allow_origins=_cors_origins,  # empty by default: same-origin dashboard only
    allow_credentials=False,
    allow_methods=["GET", "POST"],
    allow_headers=["Content-Type", "X-Auth-Token", "X-Role"],
)

MAX_WS_MESSAGE = 64 * 1024
MAX_PROMPT_LEN = 2000
MAX_TELEMETRY_LISTENERS = int(os.getenv("MAX_TELEMETRY_LISTENERS", "20"))
MAX_CONCURRENT_AI_TASKS = 3
PRESET_NAME_RE = re.compile(r"^[A-Za-z0-9_-]{1,32}$")


def _build_allowed_hosts() -> list:
    explicit = [h.strip() for h in os.getenv("ALLOWED_HOSTS", "").split(",") if h.strip()]
    if explicit:
        return explicit
    hosts = ["localhost", "127.0.0.1", "[::1]", "testserver"]
    public = os.getenv("RAILWAY_PUBLIC_DOMAIN", "").strip()
    if public:
        hosts.append(public)
    elif _running_in_container():
        return ["*"]  # behind a platform proxy with unknown hostname; set ALLOWED_HOSTS to tighten
    return hosts


app.add_middleware(TrustedHostMiddleware, allowed_hosts=_build_allowed_hosts())


class IpRateLimiter:
    """Sliding-window per-IP limiter with bounded memory."""

    def __init__(self, max_keys: int = 4096):
        self.hits: Dict[str, list] = {}
        self.max_keys = max_keys

    def allow(self, key: str, limit: int, window: float) -> bool:
        now = time.monotonic()
        if key not in self.hits and len(self.hits) >= self.max_keys:
            for k in [k for k, v in self.hits.items() if not v or now - v[-1] > window]:
                del self.hits[k]
            if len(self.hits) >= self.max_keys:
                del self.hits[next(iter(self.hits))]
        q = [t for t in self.hits.get(key, []) if now - t < window]
        if len(q) >= limit:
            self.hits[key] = q
            return False
        q.append(now)
        self.hits[key] = q
        return True


ip_limiter = IpRateLimiter()
_active_ai_tasks = 0


def client_ip(conn) -> str:
    return conn.client.host if conn.client else "unknown"


@app.middleware("http")
async def security_headers(request: Request, call_next):
    response = await call_next(request)
    response.headers.setdefault("X-Content-Type-Options", "nosniff")
    response.headers.setdefault("X-Frame-Options", "DENY")
    response.headers.setdefault("Referrer-Policy", "no-referrer")
    return response


def token_valid(token: Optional[str]) -> bool:
    if not token or not config.secret_token:
        return False
    return hmac.compare_digest(token.encode("utf-8"), config.secret_token.encode("utf-8"))


def num(value: Any, default: float, lo: float, hi: float) -> float:
    """Parse a finite float within [lo, hi]; reject NaN/inf/garbage."""
    if value is None:
        return default
    try:
        v = float(value)
    except (TypeError, ValueError):
        raise HTTPException(status_code=400, detail="Invalid numeric value")
    if not math.isfinite(v) or v < lo or v > hi:
        raise HTTPException(status_code=400, detail="Numeric value out of range")
    return v


COORD = 30_000_000.0

def get_user_role(auth_token: Optional[str] = None, role_header: Optional[str] = None) -> UserRole:
    """Role is derived ONLY from a valid token. X-Role may merely downgrade."""
    if not token_valid(auth_token):
        return UserRole.VIEWER
    if role_header == "streamer":
        return UserRole.STREAMER
    if role_header == "ai_agent":
        return UserRole.AI_AGENT
    if role_header == "viewer":
        return UserRole.VIEWER
    return UserRole.ADMIN


def require_auth(auth_token: Optional[str]) -> None:
    if not token_valid(auth_token):
        raise HTTPException(status_code=401, detail="Authentication required")


@app.get("/api/status")
async def get_status():
    return camera_controller.get_status()

@app.post("/api/move")
async def move_camera(
    body: Dict[str, Any] = Body(...),
    x_token: Optional[str] = Header(None, alias="X-Auth-Token"),
    x_role: Optional[str] = Header("streamer", alias="X-Role")
):
    role = get_user_role(x_token, x_role)
    result = await camera_controller.move_camera(
        x=num(body.get("x"), 0.0, -COORD, COORD),
        y=num(body.get("y"), 100.0, -4096, 4096),
        z=num(body.get("z"), 0.0, -COORD, COORD),
        pitch=num(body.get("pitch"), None, -90, 90),
        yaw=num(body.get("yaw"), None, -3600, 3600),
        roll=num(body.get("roll"), 0.0, -180, 180),
        duration=num(body.get("duration"), 1.0, 0.05, 60),
        smoothing=str(body.get("smoothing", "cinematic"))[:32],
        caller_role=role,
        caller_id=f"web_{role.value}"
    )
    if not result.get("success"):
        raise HTTPException(status_code=400, detail=result.get("message"))
    return result

@app.post("/api/orbit")
async def start_orbit(
    body: Dict[str, Any] = Body(...),
    x_token: Optional[str] = Header(None, alias="X-Auth-Token"),
    x_role: Optional[str] = Header("streamer", alias="X-Role")
):
    role = get_user_role(x_token, x_role)
    result = await camera_controller.start_orbit(
        center_x=num(body.get("center_x"), 0.0, -COORD, COORD),
        center_y=num(body.get("center_y"), 100.0, -4096, 4096),
        center_z=num(body.get("center_z"), 0.0, -COORD, COORD),
        radius=num(body.get("radius"), 15.0, 0.5, 500),
        speed_deg_sec=num(body.get("speed"), 15.0, -360, 360),
        height_offset=num(body.get("height_offset"), 5.0, -500, 500),
        caller_role=role,
        caller_id=f"web_{role.value}"
    )
    if not result.get("success"):
        raise HTTPException(status_code=400, detail=result.get("message"))
    return result

@app.post("/api/camera/return_to_player")
async def return_to_player(
    x_token: Optional[str] = Header(None, alias="X-Auth-Token"),
    x_role: Optional[str] = Header("streamer", alias="X-Role")
):
    require_auth(x_token)
    await camera_controller.send_to_client({"type": "RETURN_TO_PLAYER"})
    return {"success": True, "message": "Returning camera to player"}

@app.post("/api/fov")
async def set_fov(
    body: Dict[str, Any] = Body(...),
    x_token: Optional[str] = Header(None, alias="X-Auth-Token"),
    x_role: Optional[str] = Header("streamer", alias="X-Role")
):
    role = get_user_role(x_token, x_role)
    result = await camera_controller.set_fov(
        fov=num(body.get("fov"), 70.0, 10, 130),
        duration=num(body.get("duration"), 0.5, 0.05, 60),
        caller_role=role,
        caller_id=f"web_{role.value}"
    )
    if not result.get("success"):
        raise HTTPException(status_code=400, detail=result.get("message"))
    return result

@app.get("/api/presets")
async def get_presets():
    return config.presets

@app.post("/api/presets/apply")
async def apply_preset(
    body: Dict[str, Any] = Body(...),
    x_token: Optional[str] = Header(None, alias="X-Auth-Token"),
    x_role: Optional[str] = Header("streamer", alias="X-Role")
):
    role = get_user_role(x_token, x_role)
    name = str(body.get("name", ""))
    if not PRESET_NAME_RE.fullmatch(name):
        raise HTTPException(status_code=400, detail="Invalid preset name")
    duration = num(body.get("duration"), 1.5, 0.05, 60)
    result = await camera_controller.apply_preset(
        name=name,
        duration=duration,
        caller_role=role,
        caller_id=f"web_{role.value}"
    )
    if not result.get("success"):
        raise HTTPException(status_code=400, detail=result.get("message"))
    return result

@app.post("/api/presets/save")
async def save_preset(
    body: Dict[str, Any] = Body(...),
    x_token: Optional[str] = Header(None, alias="X-Auth-Token"),
    x_role: Optional[str] = Header("streamer", alias="X-Role")
):
    role = get_user_role(x_token, x_role)
    name = str(body.get("name", ""))
    if not PRESET_NAME_RE.fullmatch(name):
        raise HTTPException(status_code=400, detail="Invalid preset name (1-32 chars: letters, digits, _ or -)")
    description = str(body.get("description", ""))[:256]
    result = await camera_controller.save_preset(
        name=name,
        description=description,
        caller_role=role,
        caller_id=f"web_{role.value}"
    )
    if not result.get("success"):
        raise HTTPException(status_code=400, detail=result.get("message"))
    return result

@app.post("/api/recording/start")
async def start_recording(
    x_token: Optional[str] = Header(None, alias="X-Auth-Token"),
    x_role: Optional[str] = Header("streamer", alias="X-Role")
):
    role = get_user_role(x_token, x_role)
    result = await camera_controller.start_recording(caller_role=role, caller_id=f"web_{role.value}")
    if not result.get("success"):
        raise HTTPException(status_code=400, detail=result.get("message"))
    return result

@app.post("/api/recording/stop")
async def stop_recording(
    x_token: Optional[str] = Header(None, alias="X-Auth-Token"),
    x_role: Optional[str] = Header("streamer", alias="X-Role")
):
    role = get_user_role(x_token, x_role)
    result = await camera_controller.stop_recording(caller_role=role, caller_id=f"web_{role.value}")
    if not result.get("success"):
        raise HTTPException(status_code=400, detail=result.get("message"))
    return result

@app.post("/api/shaders")
async def set_shader(
    body: Dict[str, Any] = Body(...),
    x_token: Optional[str] = Header(None, alias="X-Auth-Token"),
    x_role: Optional[str] = Header("streamer", alias="X-Role")
):
    require_auth(x_token)
    role = get_user_role(x_token, x_role)
    result = await camera_controller.set_shader(
        shaderpack=str(body.get("shaderpack", ""))[:64],
        profile=str(body.get("profile", "High"))[:32],
        caller_role=role,
        caller_id=f"web_{role.value}"
    )
    if not result.get("success"):
        raise HTTPException(status_code=400, detail=result.get("message"))
    return result

@app.post("/api/emergency_stop")
async def emergency_stop(
    body: Dict[str, Any] = Body(default={}),
    x_token: Optional[str] = Header(None, alias="X-Auth-Token"),
    x_role: Optional[str] = Header("streamer", alias="X-Role")
):
    require_auth(x_token)
    role = get_user_role(x_token, x_role)
    reason = str(body.get("reason", "Web user pressed emergency STOP-CRANE"))[:200]
    result = await camera_controller.emergency_stop(reason=reason, caller_role=role, caller_id=f"web_{role.value}")
    return result

@app.post("/api/emergency_reset")
async def emergency_reset(
    body: Dict[str, Any] = Body(default={}),
    x_token: Optional[str] = Header(None, alias="X-Auth-Token")
):
    if not token_valid(x_token):
        raise HTTPException(status_code=401, detail="Admin token required")
    ok, msg = policy_engine.reset_emergency_lock(UserRole.ADMIN)
    await audit_logger.log("admin", "admin_web", "emergency_reset", {}, status="allowed")
    await camera_controller.broadcast_telemetry()
    return {"success": ok, "message": msg}

@app.get("/api/logs")
async def get_logs(
    limit: int = Query(50, ge=1, le=200),
    x_token: Optional[str] = Header(None, alias="X-Auth-Token")
):
    require_auth(x_token)
    logs = await audit_logger.get_logs(limit=limit)
    return logs

@app.get("/api/blacklist")
async def get_blacklist():
    return config.blacklist_zones

@app.get("/api/ai/status")
async def get_ai_status():
    return ai_director.get_status()

@app.get("/api/ai/models")
async def get_ai_models(refresh: bool = Query(False), x_token: Optional[str] = Header(None, alias="X-Auth-Token")):
    if refresh:
        require_auth(x_token)
    models = await ai_director.get_available_models(force_refresh=refresh)
    return {
        "selected_model": ai_director.get_status()["selected_model"],
        "last_used_model": ai_director.get_status()["model"],
        "models": models,
    }

@app.post("/api/ai/model")
async def set_ai_model(
    body: Dict[str, Any] = Body(...),
    x_token: Optional[str] = Header(None, alias="X-Auth-Token")
):
    require_auth(x_token)
    model_id = str(body.get("model", "auto")).strip()
    return ai_director.set_model(model_id)

@app.post("/api/ai/chat")
async def ai_chat(
    request: Request,
    body: Dict[str, Any] = Body(...),
    x_token: Optional[str] = Header(None, alias="X-Auth-Token")
):
    require_auth(x_token)
    if not ip_limiter.allow(f"ai:{client_ip(request)}", 10, 60.0):
        raise HTTPException(status_code=429, detail="Too many AI requests, slow down")
    prompt = str(body.get("prompt", "")).strip()[:MAX_PROMPT_LEN]
    player = str(body["player"])[:32] if body.get("player") else None
    source = "web"
    model = str(body["model"])[:100] if body.get("model") else None
    result = await ai_director.chat(prompt=prompt, player_name=player, source=source, override_model=model)
    return result

@app.post("/api/ai/reset")
async def ai_reset(x_token: Optional[str] = Header(None, alias="X-Auth-Token")):
    require_auth(x_token)
    ai_director.clear_history()
    return {"success": True, "message": "История диалога ИИ-оператора очищена"}

@app.websocket("/ws/telemetry")
async def websocket_telemetry(websocket: WebSocket):
    if not token_valid(websocket.headers.get("x-auth-token") or websocket.query_params.get("token")):
        await websocket.close(code=1008)
        return
    if len(camera_controller.telemetry_listeners) >= MAX_TELEMETRY_LISTENERS:
        await websocket.close(code=1013)  # try again later
        return
    await websocket.accept()
    await camera_controller.register_telemetry_listener(websocket)
    ip = client_ip(websocket)
    try:
        await websocket.send_text(camera_controller.get_status().model_dump_json())
        while True:
            msg = await websocket.receive_text()
            if len(msg) > 1024 or not ip_limiter.allow(f"wst:{ip}", 60, 10.0):
                await websocket.close(code=1008)
                break
    except WebSocketDisconnect:
        pass
    finally:
        await camera_controller.unregister_telemetry_listener(websocket)

@app.websocket("/ws/client")
async def websocket_minecraft_client(websocket: WebSocket):
    global _active_ai_tasks
    if not token_valid(websocket.headers.get("x-auth-token") or websocket.query_params.get("token")):
        await websocket.close(code=1008)
        return
    await websocket.accept()
    await camera_controller.register_client(websocket)
    ip = client_ip(websocket)
    try:
        while True:
            data_raw = await websocket.receive_text()
            if len(data_raw) > MAX_WS_MESSAGE:
                await websocket.close(code=1009)
                break
            if not ip_limiter.allow(f"wsc:{ip}", 200, 10.0):
                await websocket.close(code=1008)  # message flood
                break
            try:
                pkt = json.loads(data_raw)
                if not isinstance(pkt, dict):
                    continue
                pkt_type = pkt.get("type")
                if pkt_type == "TELEMETRY":
                    pos = camera_controller.status.position
                    def _tv(key, cur, lo, hi):
                        try:
                            v = float(pkt.get(key, cur))
                        except (TypeError, ValueError):
                            return cur
                        return v if math.isfinite(v) and lo <= v <= hi else cur
                    pos.x = _tv("x", pos.x, -COORD, COORD)
                    pos.y = _tv("y", pos.y, -COORD, COORD)
                    pos.z = _tv("z", pos.z, -COORD, COORD)
                    pos.pitch = _tv("pitch", pos.pitch, -90, 90)
                    pos.yaw = _tv("yaw", pos.yaw, -36000, 36000)
                    pos.roll = _tv("roll", pos.roll, -180, 180)
                    pos.fov = _tv("fov", pos.fov, 10, 130)
                    if "player_x" in pkt and "player_y" in pkt and "player_z" in pkt:
                        camera_controller.update_player_position(
                            _tv("player_x", 0.0, -COORD, COORD),
                            _tv("player_y", 0.0, -COORD, COORD),
                            _tv("player_z", 0.0, -COORD, COORD),
                        )
                    camera_controller.player_yaw = _tv("player_yaw", camera_controller.player_yaw, -36000, 36000)
                    camera_controller.player_pitch = _tv("player_pitch", camera_controller.player_pitch, -90, 90)
                    if isinstance(pkt.get("nearby_players"), list):
                        clean_np = []
                        for item in pkt["nearby_players"][:12]:
                            if isinstance(item, dict) and item.get("name"):
                                try:
                                    clean_np.append({
                                        "name": str(item["name"])[:24],
                                        "x": float(item["x"]),
                                        "y": float(item["y"]),
                                        "z": float(item["z"]),
                                    })
                                except (TypeError, ValueError, KeyError):
                                    pass
                        camera_controller.nearby_players = clean_np
                    camera_controller.status.fps = _tv("fps", 60.0, 0, 10000)
                    camera_controller.status.ping_ms = _tv("ping", 5.0, 0, 100000)
                    if "obs_connected" in pkt:
                        camera_controller.status.obs_connected = bool(pkt["obs_connected"])
                    if "is_recording" in pkt:
                        camera_controller.status.is_recording = bool(pkt["is_recording"])
                    await camera_controller.broadcast_telemetry()
                elif pkt_type == "RECORDING_STATE":
                    camera_controller.status.is_recording = bool(pkt.get("recording", False))
                    await camera_controller.broadcast_telemetry()
                elif pkt_type == "AI_PROMPT":
                    prompt_text = str(pkt.get("prompt", "")).strip()[:MAX_PROMPT_LEN]
                    player_name = str(pkt["player"])[:32] if pkt.get("player") else None
                    async def _run_ai_and_reply(p_text: str, p_name: Optional[str]):
                        global _active_ai_tasks
                        try:
                            res = await ai_director.chat(prompt=p_text, player_name=p_name, source="minecraft")
                            await camera_controller.send_to_client({
                                "type": "AI_REPLY",
                                "success": res.get("success", False),
                                "reply": res.get("reply", ""),
                                "model": res.get("model", ""),
                                "actions": [a.get("tool") for a in (res.get("actions") or [])],
                            })
                        finally:
                            _active_ai_tasks -= 1
                    if not prompt_text or _active_ai_tasks >= MAX_CONCURRENT_AI_TASKS \
                            or not ip_limiter.allow(f"ai:{ip}", 10, 60.0):
                        continue
                    _active_ai_tasks += 1
                    asyncio.create_task(_run_ai_and_reply(prompt_text, player_name))
            except Exception as e:
                print(f"[WS Client] Error handling packet: {type(e).__name__}")
    except WebSocketDisconnect:
        pass
    finally:
        await camera_controller.unregister_client(websocket)

if WEB_DIR.exists():
    app.mount("/static", StaticFiles(directory=str(WEB_DIR)), name="static")

    @app.get("/")
    async def serve_index():
        index_file = WEB_DIR / "index.html"
        if index_file.exists():
            return FileResponse(str(index_file))
        return JSONResponse({"status": "AI Camera Operator Core Running", "mcp": True})
