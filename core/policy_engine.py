import time
import math
from typing import Tuple, Optional, Dict, Any, List
from core.config import config
from core.models import UserRole, CameraPosition
from core.audit_logger import audit_logger

BANNED_WORDS = {"cheat", "nuke", "dox", "crash", "exploit", "swastika"}

# Hard bounds so a single request can never schedule an unbounded amount of work.
MAX_DURATION_SEC = 60.0
MAX_ORBIT_RADIUS = 500.0
MAX_ORBIT_SPEED = 360.0
MAX_ORBIT_HEIGHT = 500.0
MAX_TRACKED_CALLERS = 1024
CALLER_STATE_TTL_SEC = 600.0
ORBIT_SAMPLE_POINTS = 72

Vec3 = Tuple[float, float, float]


def _in_zone(p: Vec3, zone: Dict[str, Any]) -> bool:
    mn, mx = zone.get("min", [0, 0, 0]), zone.get("max", [0, 0, 0])
    return all(mn[i] <= p[i] <= mx[i] for i in range(3))


def _segment_hits_zone(p0: Vec3, p1: Vec3, zone: Dict[str, Any]) -> bool:
    """Slab test: does the straight segment p0->p1 intersect the zone AABB?"""
    mn, mx = zone.get("min", [0, 0, 0]), zone.get("max", [0, 0, 0])
    t0, t1 = 0.0, 1.0
    for i in range(3):
        d = p1[i] - p0[i]
        if abs(d) < 1e-9:
            if p0[i] < mn[i] or p0[i] > mx[i]:
                return False
            continue
        ta, tb = (mn[i] - p0[i]) / d, (mx[i] - p0[i]) / d
        if ta > tb:
            ta, tb = tb, ta
        t0, t1 = max(t0, ta), min(t1, tb)
        if t0 > t1:
            return False
    return True


def _finite(v: Any) -> Optional[float]:
    try:
        f = float(v)
    except (TypeError, ValueError):
        return None
    return f if math.isfinite(f) else None


class RateLimiter:
    def __init__(self, max_callers: int = MAX_TRACKED_CALLERS, ttl: float = CALLER_STATE_TTL_SEC):
        self.callers: Dict[str, Dict[str, Any]] = {}
        self.max_callers = max_callers
        self.ttl = ttl

    def _prune(self, now: float) -> None:
        if len(self.callers) < self.max_callers:
            return
        for k in [k for k, s in self.callers.items() if now - s["last_update"] > self.ttl]:
            del self.callers[k]
        while len(self.callers) >= self.max_callers:
            oldest = min(self.callers, key=lambda k: self.callers[k]["last_update"])
            del self.callers[oldest]

    def check_limit(self, caller_id: str, max_per_sec: float) -> Tuple[bool, float]:
        if max_per_sec <= 0:
            return False, 999.0
        if max_per_sec >= 100:
            return True, 0.0

        now = time.time()
        state = self.callers.get(caller_id)
        if not state:
            self._prune(now)
            state = self.callers[caller_id] = {
                "tokens": max_per_sec,
                "last_update": now,
                "capacity": max_per_sec
            }

        elapsed = now - state["last_update"]
        state["last_update"] = now
        state["tokens"] = min(state["capacity"], state["tokens"] + elapsed * max_per_sec)

        if state["tokens"] >= 1.0:
            state["tokens"] -= 1.0
            return True, 0.0
        else:
            time_needed = (1.0 - state["tokens"]) / max_per_sec
            return False, time_needed

class PolicyEngine:
    def __init__(self):
        self.rate_limiter = RateLimiter()
        self.emergency_locked: bool = False
        self.emergency_reason: Optional[str] = None
        self.last_jump_times: Dict[str, float] = {}

    def is_locked(self) -> bool:
        return self.emergency_locked

    def trigger_emergency_stop(self, reason: str = "Emergency stop triggered") -> Tuple[bool, str]:
        self.emergency_locked = True
        self.emergency_reason = reason
        return True, f"Emergency lock activated: {reason}"

    def reset_emergency_lock(self, role: UserRole) -> Tuple[bool, str]:
        if role != UserRole.ADMIN:
            return False, "Only Admin can release the emergency lock"
        self.emergency_locked = False
        self.emergency_reason = None
        return True, "Emergency lock released"

    def _record_jump(self, key: str, now: float) -> None:
        if len(self.last_jump_times) >= MAX_TRACKED_CALLERS:
            for k in [k for k, t in self.last_jump_times.items() if now - t > CALLER_STATE_TTL_SEC]:
                del self.last_jump_times[k]
            while len(self.last_jump_times) >= MAX_TRACKED_CALLERS:
                del self.last_jump_times[min(self.last_jump_times, key=self.last_jump_times.get)]
        self.last_jump_times[key] = now

    @staticmethod
    def _find_blocking_zone(points: List[Vec3], path_from: Optional[Vec3]) -> Optional[Tuple[Dict[str, Any], Vec3]]:
        """Return (zone, point) if any point, or the straight path path_from->points[0], is blacklisted."""
        for zone in config.blacklist_zones:
            for p in points:
                if _in_zone(p, zone):
                    return zone, p
            # Straight-line travel to the first point (interpolation path); a camera that is
            # already inside a zone may still leave it, only its destination is checked.
            if path_from is not None and points and not _in_zone(path_from, zone):
                if _segment_hits_zone(path_from, points[0], zone):
                    return zone, points[0]
        return None

    async def validate_action(
        self,
        role: UserRole,
        caller_id: str,
        action: str,
        parameters: Dict[str, Any],
        current_pos: Optional[CameraPosition] = None
    ) -> Tuple[bool, str, Dict[str, Any]]:
        async def deny(msg: str):
            await audit_logger.log(role.value, caller_id, action, parameters, status="denied", reason=msg)
            return False, msg, parameters

        if self.emergency_locked and action not in ("emergency_reset", "get_status", "get_logs", "emergency_stop"):
            return await deny(f"Operation denied: Emergency stop is active ({self.emergency_reason})")

        if role == UserRole.VIEWER and action not in ("get_status", "get_logs", "list_presets"):
            return await deny("Operation denied: Viewers have read-only access")

        role_cfg = config.roles_config.get(role.value, {})
        max_rate = role_cfg.get("rate_limit_per_sec", 1.0)
        # Keyed by authenticated role/identity, never by client-supplied strings,
        # so varying caller_id cannot mint fresh token buckets.
        allowed, retry_after = self.rate_limiter.check_limit(role.value, max_rate)
        if not allowed:
            return await deny(f"Rate limit exceeded for {role.value}. Retry in {retry_after:.2f}s")

        if action == "set_shader" and not role_cfg.get("allow_shaders", False):
            return await deny(f"Role '{role.value}' is not allowed to modify shader settings")

        if action == "emergency_stop" and role == UserRole.AI_AGENT and not role_cfg.get("allow_ai_emergency_stop", False):
            return await deny("AI agent is not allowed to trigger emergency stop")

        for k in ("name", "description", "caption", "reason", "subtitle"):
            if k in parameters and isinstance(parameters[k], str):
                text_lower = parameters[k].lower()
                if any(bad in text_lower for bad in BANNED_WORDS):
                    return await deny(f"Prohibited word detected in parameter '{k}'")

        modified_params = dict(parameters)

        # Bound durations everywhere: no multi-million-tick interpolation tasks.
        for dk in ("duration_sec", "duration"):
            if dk in parameters:
                d = _finite(parameters[dk])
                if d is None:
                    return await deny(f"Invalid {dk}")
                modified_params[dk] = max(0.0, min(MAX_DURATION_SEC, d))

        for ak, lo, hi in (("pitch", -90.0, 90.0), ("yaw", -36000.0, 36000.0),
                           ("roll", -180.0, 180.0), ("fov", 10.0, 130.0)):
            if ak in parameters:
                v = _finite(parameters[ak])
                if v is None:
                    return await deny(f"Invalid {ak}")
                modified_params[ak] = max(lo, min(hi, v))

        is_orbit = action == "orbit"
        if is_orbit:
            radius, speed, height = (_finite(parameters.get(k)) for k in ("radius", "speed_deg_sec", "height_offset"))
            if radius is None or speed is None or height is None:
                return await deny("Invalid orbit parameters")
            modified_params["radius"] = max(0.5, min(MAX_ORBIT_RADIUS, radius))
            modified_params["speed_deg_sec"] = max(-MAX_ORBIT_SPEED, min(MAX_ORBIT_SPEED, speed))
            modified_params["height_offset"] = max(-MAX_ORBIT_HEIGHT, min(MAX_ORBIT_HEIGHT, height))

        if "x" in parameters and "y" in parameters and "z" in parameters:
            coords = [_finite(parameters[k]) for k in ("x", "y", "z")]
            if None in coords:
                return await deny("Invalid coordinates")
            x, y, z = coords

            if current_pos and role in (UserRole.STREAMER, UserRole.AI_AGENT):
                dist = math.sqrt((x - current_pos.x)**2 + (y - current_pos.y)**2 + (z - current_pos.z)**2)
                max_jump = config.safety_config.get("max_instant_jump_distance", 250.0)
                duration = modified_params.get("duration_sec", 1.0)
                if dist > max_jump and duration < 1.0:
                    now = time.time()
                    last_time = self.last_jump_times.get(role.value, 0.0)
                    if now - last_time < 3.0:
                        return await deny(f"Large teleport ({dist:.1f}m) on cooldown. Use smoothing duration or wait 3s")
                    self._record_jump(role.value, now)

            clamp = config.safety_config.get("world_clamp", {})
            clamped_x = max(clamp.get("min_x", -10000.0), min(clamp.get("max_x", 10000.0), x))
            clamped_y = max(clamp.get("min_y", -64.0), min(clamp.get("max_y", 320.0), y))
            clamped_z = max(clamp.get("min_z", -10000.0), min(clamp.get("max_z", 10000.0), z))
            modified_params["x"], modified_params["y"], modified_params["z"] = clamped_x, clamped_y, clamped_z

            if not role_cfg.get("allow_blacklist_bypass", False):
                start: Optional[Vec3] = (current_pos.x, current_pos.y, current_pos.z) if current_pos else None
                if is_orbit:
                    r = modified_params["radius"]
                    cy = clamped_y + modified_params["height_offset"]
                    pts: List[Vec3] = [(clamped_x, clamped_y, clamped_z)]
                    for i in range(ORBIT_SAMPLE_POINTS):
                        a = 2 * math.pi * i / ORBIT_SAMPLE_POINTS
                        pts.append((clamped_x + r * math.cos(a), cy, clamped_z + r * math.sin(a)))
                    # The camera snaps from its current position to the circle at angle ~0
                    hit = self._find_blocking_zone(pts, None)
                    if hit is None and start is not None:
                        hit = self._find_blocking_zone([pts[1]], start)
                else:
                    hit = self._find_blocking_zone([(clamped_x, clamped_y, clamped_z)], start)
                if hit:
                    zone, p = hit
                    return await deny(f"Target/path ({p[0]:.1f}, {p[1]:.1f}, {p[2]:.1f}) intersects blacklisted zone '{zone.get('name')}'")

        await audit_logger.log(role.value, caller_id, action, modified_params, status="allowed")
        return True, "Action allowed", modified_params

policy_engine = PolicyEngine()
