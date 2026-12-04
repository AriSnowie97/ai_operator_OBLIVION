"""Manual smoke test for a deployed Core instance (NOT a pytest test).

Usage:
    set RAILWAY_WS_URL=wss://<your-host>/ws/client
    set SECRET_TOKEN=<token>
    python test_railway.py

Nothing runs on import, so pytest collection never touches a production host.
"""
import asyncio
import json
import os
import ssl
import sys


async def run_check(url: str, token: str) -> None:
    import websockets

    ssl_ctx = ssl.create_default_context() if url.startswith("wss://") else None
    print(f"Connecting to: {url}")
    try:
        async with websockets.connect(
            url, ssl=ssl_ctx, open_timeout=10, additional_headers={"X-Auth-Token": token}
        ) as ws:
            print("CONNECTED! Sending telemetry...")
            payload = {
                "type": "TELEMETRY",
                "x": 0.0, "y": 100.0, "z": 0.0,
                "pitch": 0.0, "yaw": 0.0, "roll": 0.0,
                "fov": 70.0, "fps": 60.0, "ping": 10.0,
                "is_recording": False, "shader": "none"
            }
            await ws.send(json.dumps(payload))
            print("Telemetry sent! Waiting for commands...")
            msg = await asyncio.wait_for(ws.recv(), timeout=5.0)
            print(f"Received from Core: {msg}")
    except asyncio.TimeoutError:
        print("Connected OK - no commands received (server waiting for more clients).")
    except Exception as e:
        print(f"ERROR: {type(e).__name__}: {e}")


def main() -> int:
    url = os.getenv("RAILWAY_WS_URL", "").strip()
    token = os.getenv("SECRET_TOKEN", "").strip()
    if not url or not token:
        print("Set RAILWAY_WS_URL (wss://host/ws/client) and SECRET_TOKEN first.", file=sys.stderr)
        return 2
    asyncio.run(run_check(url, token))
    return 0


if __name__ == "__main__":
    sys.exit(main())
