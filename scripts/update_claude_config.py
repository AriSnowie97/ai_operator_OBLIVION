"""Point the Claude Desktop 'minecraft-camera' MCP server at a Core API URL.

Usage:
    python scripts/update_claude_config.py https://your-core.example.com
    (or set CORE_API_URL; override config locations with CLAUDE_CONFIG_PATHS, os.pathsep-separated)
"""
import json
import os
import sys
from pathlib import Path


def default_config_paths():
    override = os.getenv("CLAUDE_CONFIG_PATHS")
    if override:
        return [Path(p) for p in override.split(os.pathsep) if p]
    paths = []
    appdata = os.getenv("APPDATA")
    local = os.getenv("LOCALAPPDATA")
    if local:
        paths.extend(Path(local).glob("Packages/Claude_*/LocalCache/Roaming/Claude/claude_desktop_config.json"))
    if appdata:
        paths.append(Path(appdata) / "Claude" / "claude_desktop_config.json")
    return paths


def update(core_url: str, paths=None) -> None:
    if not core_url.startswith("https://") and not core_url.startswith(("http://localhost", "http://127.0.0.1")):
        raise SystemExit("CORE_API_URL must be https:// (http only for localhost)")
    for p in (paths if paths is not None else default_config_paths()):
        if not p.exists():
            continue
        try:
            with open(p, "r", encoding="utf-8") as f:
                data = json.load(f)
            if "minecraft-camera" in data.get("mcpServers", {}):
                data["mcpServers"]["minecraft-camera"].setdefault("env", {})["CORE_API_URL"] = core_url
                with open(p, "w", encoding="utf-8") as f:
                    json.dump(data, f, indent=2, ensure_ascii=False)
                print(f"[OK] Updated {p}")
        except Exception as e:
            print(f"[ERR] Failed {p}: {e}")


if __name__ == "__main__":
    url = (sys.argv[1] if len(sys.argv) > 1 else os.getenv("CORE_API_URL", "")).strip()
    if not url:
        raise SystemExit("Usage: update_claude_config.py <core-url>  (or set CORE_API_URL)")
    update(url)
