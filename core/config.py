import os
import json
import tempfile
import threading
import secrets
import yaml
from pathlib import Path
from typing import Dict, Any, List

BASE_DIR = Path(__file__).resolve().parent.parent
CONFIG_DIR = BASE_DIR / "configs"

def _running_in_container() -> bool:
    return (os.path.exists("/.dockerenv") or bool(os.getenv("RAILWAY_ENVIRONMENT"))
            or bool(os.getenv("KUBERNETES_SERVICE_HOST")) or os.getenv("RUNNING_IN_CONTAINER") == "1")


def _atomic_write_json(path: Path, data: Any) -> None:
    """Write JSON to a temp file in the same dir, fsync, then atomically replace the target."""
    fd, tmp = tempfile.mkstemp(dir=str(path.parent), prefix=path.name + ".", suffix=".tmp")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f, indent=2, ensure_ascii=False)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
    except BaseException:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise


class Config:
    def __init__(self):
        self.config_path = CONFIG_DIR / "config.yaml"
        self.blacklist_path = CONFIG_DIR / "blacklist_zones.json"
        self.presets_path = CONFIG_DIR / "presets.json"
        
        self.raw_config: Dict[str, Any] = self._load_yaml(self.config_path)
        self.blacklist_zones: List[Dict[str, Any]] = self._load_json(self.blacklist_path, [])
        self.presets: Dict[str, Any] = self._load_json(self.presets_path, {})
        
        server_cfg = self.raw_config.get("server", {})
        self._write_lock = threading.Lock()
        # Bind loopback by default; only containers (where the platform proxy needs it) bind all interfaces.
        default_host = "0.0.0.0" if _running_in_container() else "127.0.0.1"
        self.host: str = os.getenv("HOST") or default_host
        self.port: int = int(os.getenv("PORT", server_cfg.get("port", 8000)))
        # Never ship a default secret. If SECRET_TOKEN is unset or too short, generate a random
        # per-process token so privileged endpoints stay locked until the operator configures one.
        token = os.getenv("SECRET_TOKEN", "")
        if len(token) < 16:
            print("[SECURITY] SECRET_TOKEN is not set or shorter than 16 chars - privileged API is locked. "
                  "Set a strong SECRET_TOKEN environment variable.")
            token = secrets.token_urlsafe(32)
        self.secret_token: str = token
        
        self.roles_config = self.raw_config.get("roles", {})
        self.safety_config = self.raw_config.get("safety", {})
        self.obs_config = self.raw_config.get("obs", {})
        
    def _load_yaml(self, path: Path) -> Dict[str, Any]:
        if path.exists():
            with open(path, "r", encoding="utf-8") as f:
                return yaml.safe_load(f) or {}
        return {}

    def _load_json(self, path: Path, default: Any) -> Any:
        if path.exists():
            with open(path, "r", encoding="utf-8") as f:
                return json.load(f)
        return default

    def save_presets(self, presets_data: Dict[str, Any]):
        with self._write_lock:
            _atomic_write_json(self.presets_path, presets_data)
            self.presets = presets_data

    def save_blacklist(self, blacklist_data: List[Dict[str, Any]]):
        with self._write_lock:
            _atomic_write_json(self.blacklist_path, blacklist_data)
            self.blacklist_zones = blacklist_data

config = Config()
