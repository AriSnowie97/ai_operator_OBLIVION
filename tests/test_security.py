"""Security regression tests (auth, policy path checks, rate limiter bounds). Run: pytest tests/test_security.py"""
import asyncio
import os
import sys
from pathlib import Path

os.environ.setdefault("SECRET_TOKEN", "test-secret-token-0123456789abcdef")
os.environ["CORE_API_URL"] = ""
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from fastapi.testclient import TestClient

from core.models import UserRole, CameraPosition
from core.policy_engine import policy_engine, RateLimiter
from core.server import app

TOKEN = os.environ["SECRET_TOKEN"]
AUTH = {"X-Auth-Token": TOKEN}


def run(coro):
    return asyncio.run(coro)


def test_auth_required_on_privileged_endpoints():
    with TestClient(app) as c:
        assert c.get("/api/logs").status_code == 401
        assert c.post("/api/ai/chat", json={"prompt": "hi"}).status_code == 401
        assert c.post("/api/emergency_reset").status_code == 401
        assert c.post("/api/shaders", json={"shaderpack": "x"}).status_code == 401
        assert c.get("/api/logs", headers={"X-Auth-Token": "wrong"}).status_code == 401
        assert c.get("/api/logs", headers=AUTH).status_code == 200
        # X-Role alone must not grant admin
        r = c.post("/api/move", json={"x": 1, "y": 100, "z": 1}, headers={"X-Role": "admin"})
        assert r.status_code == 400


def test_untrusted_host_rejected():
    with TestClient(app) as c:
        assert c.get("/api/status", headers={"Host": "evil.example.com"}).status_code == 400


def test_preset_name_validation():
    with TestClient(app) as c:
        r = c.post("/api/presets/save", json={"name": "../../x"}, headers=AUTH)
        assert r.status_code == 400


def test_ws_requires_token():
    with TestClient(app) as c:
        try:
            with c.websocket_connect("/ws/telemetry"):
                assert False, "should be rejected"
        except Exception:
            pass
        with c.websocket_connect("/ws/telemetry", headers=AUTH) as ws:
            assert "position" in ws.receive_text()


def _fresh_pos(x=0.0, y=100.0, z=0.0):
    return CameraPosition(x=x, y=y, z=z)


def test_path_through_blacklist_denied():
    policy_engine.rate_limiter.callers.clear()
    # admin_bunker is y<=40 around origin; fly straight through it from below-left to below-right
    ok, msg, _ = run(policy_engine.validate_action(
        UserRole.STREAMER, "t", "move_camera",
        {"x": 200.0, "y": 0.0, "z": 0.0, "duration_sec": 5.0}, _fresh_pos(-200.0, 0.0, 0.0)))
    assert not ok and "blacklisted" in msg


def test_orbit_circle_through_blacklist_denied():
    policy_engine.rate_limiter.callers.clear()
    ok, msg, _ = run(policy_engine.validate_action(
        UserRole.AI_AGENT, "t", "orbit",
        {"x": 100.0, "y": 0.0, "z": 0.0, "radius": 100.0, "speed_deg_sec": 10.0, "height_offset": 0.0},
        _fresh_pos(300.0, 100.0, 0.0)))
    assert not ok and "blacklisted" in msg


def test_orbit_values_bounded_and_nan_rejected():
    policy_engine.rate_limiter.callers.clear()
    ok, _, p = run(policy_engine.validate_action(
        UserRole.AI_AGENT, "t", "orbit",
        {"x": 500.0, "y": 100.0, "z": 500.0, "radius": 1e9, "speed_deg_sec": 1e9, "height_offset": 5.0}))
    assert ok and p["radius"] <= 500 and p["speed_deg_sec"] <= 360
    policy_engine.rate_limiter.callers.clear()
    ok, _, _ = run(policy_engine.validate_action(
        UserRole.AI_AGENT, "t", "move_camera", {"x": float("nan"), "y": 1.0, "z": 1.0}))
    assert not ok


def test_duration_capped():
    policy_engine.rate_limiter.callers.clear()
    ok, _, p = run(policy_engine.validate_action(
        UserRole.STREAMER, "t", "move_camera",
        {"x": 500.0, "y": 100.0, "z": 500.0, "duration_sec": 1e12}))
    assert ok and p["duration_sec"] == 60.0


def test_rate_limiter_bounded_and_identity_keyed():
    rl = RateLimiter(max_callers=50, ttl=0.0)
    for i in range(500):
        rl.check_limit(f"id{i}", 2.0)
    assert len(rl.callers) <= 50
    policy_engine.rate_limiter.callers.clear()
    results = [run(policy_engine.validate_action(
        UserRole.STREAMER, f"spoof{i}", "set_fov", {"fov": 70.0, "duration_sec": 0.1}))[0] for i in range(6)]
    assert not all(results), "varying caller_id must not mint new rate-limit buckets"


if __name__ == "__main__":  # allow running without pytest
    failed = 0
    for name, fn in list(globals().items()):
        if name.startswith("test_") and callable(fn):
            try:
                fn()
                print(f"[PASS] {name}")
            except Exception as e:  # noqa: BLE001
                failed += 1
                print(f"[FAIL] {name}: {type(e).__name__}: {e}")
    sys.exit(1 if failed else 0)
