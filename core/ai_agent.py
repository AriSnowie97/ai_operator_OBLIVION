import os
import json
import time
import asyncio
import re
import math
import urllib.request
import urllib.error
from collections import OrderedDict
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from core.config import config
from core.models import UserRole
from core.camera_controller import camera_controller
from core.policy_engine import policy_engine

ROOT_DIR = Path(__file__).resolve().parent.parent
ENV_FILE = ROOT_DIR / ".env"

# Приоритетный порядок для режима "auto" (сначала умные и быстрые Flash-модели, затем lite/fallback!)
PRIORITY_MODELS = [
    "gemini-2.5-flash",
    "gemini-flash-latest",
    "gemini-3-flash-preview",
    "gemini-2.5-pro",
    "gemini-3.1-pro-preview",
    "gemini-pro-latest",
    "gemini-2.5-flash-lite",
    "gemini-3.1-flash-lite",
    "gemini-flash-lite-latest",
    "gemma-4-31b-it",
    "gemma-4-26b-a4b-it",
]

# Фильтруем специализированные не-текстовые / не-операторские модели
EXCLUDED_SUBSTRINGS = (
    "-tts",
    "-image",
    "nano-banana",
    "lyria",
    "transcribe",
    "robotics",
    "computer-use",
    "deep-research",
    "embedding",
    "aqa",
    "imagen",
    "veo",
    "antigravity-preview",
)

SYSTEM_INSTRUCTION = """Ты — «ИИ Оператор OBLIVION», профессиональный кинематографический оператор-режиссёр камеры для Minecraft-сервера OBLIVION.
Ты управляешь виртуальной камерой, плавными кино-анимациями, шейдерами Iris, повторами и записью в OBS Studio.

КРИТИЧЕСКИ ВАЖНЫЕ ПРАВИЛА:
1. ВСЕГДА вызывай инструменты (function calls), а не просто отвечай текстом!
2. АНИМАЦИЯ ПРОЛЁТА ИЗ ТОЧКИ А В ТОЧКУ Б (НИКОГДА не вызывай два `move_camera` подряд — второй мгновенно отменит первый!):
   - Для ЛЮБОЙ анимации пролёта («пролети с 1 точки ко мне», «от меня к другому игроку», «пролети над нами», «сверху вниз ко мне», «от point1 к point2») ВСЕГДА используй ОДИН вызов `fly_path`!
   - В `fly_path(points=[...], duration=..., look_at=...)` можно передавать имена точек-пресетов (`"point1"`, `"point2"`), ключевые слова (`"camera"`, `"player"`, `"above_player"`, `"front_of_player"`, `"other_player"`), НИК любого игрока из списка «Игроки рядом», или координаты `"x,y,z"`.
   - По умолчанию ставь `look_at="player"` (или ник другого игрока), чтобы камера ВСЁ ВРЕМЯ красиво держала персонажа в кадре и не смотрела в стену/пол!
3. ПОСТАНОВКА И СОХРАНЕНИЕ ТОЧЕК:
   - Если просят «поставь тут первую точку» / «сохрани тут точку 1» / «запомни точку 2» — вызывай `save_point_here(name="point1")` (или `"point2"`). Это одновременно ставит 3D-камеру там, где стоит игрок, и сохраняет её для `fly_path`!
   - Если просто «поставь камеру здесь» (без имени точки) — `pin_camera_here`.
4. ОБЛЁТ (ОРБИТА):
   - «облети вокруг меня» -> `orbit_player(target="me", radius=6, speed=22, height=2.5)`.
   - «облети вокруг <имя_игрока>» -> `orbit_player(target="<имя_игрока>")` (камера сама будет следовать за игроком, даже если он двигается!).
5. СТАТИЧНЫЕ РАКУРСЫ:
   - «поставь спереди / сзади / сбоку / сверху» -> `camera_preset_angle`.
   - «отдали / приблизь / на расстоянии N блоков» -> `frame_player`.
6. ЗАПИСЬ, ШЕЙДЕРЫ, ПОВТОРЫ:
   - «начни запись» -> `start_recording`; «стоп запись» -> `stop_recording`.
   - «включи шейдеры / Solas / Sildur / выключи шейдеры» -> `set_shader`.
   - «открой повтор / отрендери повтор» -> `replay_command`.
   - «верни меня в игру / пауза / отключи камеру» -> `pause_operator`.
7. Отвечай кратко, живо и понятно на русском языке (1–2 предложения) для чата Minecraft.
"""

TOOL_DECLARATIONS: List[Dict[str, Any]] = [
    {
        "name": "fly_path",
        "description": "ГЛАВНЫЙ инструмент для кино-анимаций! Плавно ведёт камеру через 2+ точки (пролёт от точки 1 к игроку, над головами, от меня к другому игроку и т.д.), автоматически держа цель в кадре.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "points": {
                    "type": "ARRAY",
                    "description": "Список из 2..8 точек маршрута. Каждая точка — строка: имя сохранённого пресета ('point1', 'point2'), 'camera' (текущая поставленная камера), 'player' (позиция игрока +2 блока вверх), 'front_of_player' (перед игроком на 4 блока), 'above_player' (над игроком +6 блоков), 'other_player' (ближайший другой игрок), ник игрока из списка 'Игроки рядом', или координаты 'x,y,z'.",
                    "items": {"type": "STRING"},
                },
                "duration": {"type": "NUMBER", "description": "Общая длительность пролёта в секундах (обычно 3..10, по умолчанию 4.5)"},
                "look_at": {
                    "type": "STRING",
                    "description": "Куда плавно смотрит объектив во время всего полёта: 'player' (на текущего игрока — по умолчанию!), ник другого игрока (напр. 'BEJLUKAYA'), или 'fixed' (по направлению движения).",
                },
                "loop": {"type": "BOOLEAN", "description": "Повторять анимацию по кругу (по умолчанию false)"},
                "start_recording": {"type": "BOOLEAN", "description": "Включить запись перед стартом пролёта (по умолчанию false)"},
            },
            "required": ["points"],
        },
    },
    {
        "name": "save_point_here",
        "description": "Поставить 3D-камеру прямо там, где сейчас стоит игрок, и сохранить эту точку под именем (напр. point1, point2) для дальнейших анимаций fly_path.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "name": {"type": "STRING", "description": "Короткое имя точки латиницей (напр. point1, point2, start, end)"},
                "description": {"type": "STRING", "description": "Описание точки (опционально)"},
            },
            "required": ["name"],
        },
    },
    {
        "name": "move_camera",
        "description": "Плавно переместить камеру в ОДНУ конкретную 3D-точку мира (для перелёта через 2+ точки используй fly_path!).",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "x": {"type": "NUMBER", "description": "Координата X"},
                "y": {"type": "NUMBER", "description": "Координата Y"},
                "z": {"type": "NUMBER", "description": "Координата Z"},
                "pitch": {"type": "NUMBER", "description": "Угол наклона вверх/вниз (-90..90), опционально"},
                "yaw": {"type": "NUMBER", "description": "Угол поворота горизонтально (-180..180), опционально"},
                "duration": {"type": "NUMBER", "description": "Длительность перелёта в секундах (по умолчанию 2.0)"},
                "look_at_player": {"type": "BOOLEAN", "description": "Держать игрока в кадре во время движения (по умолчанию true)"},
                "smoothing": {"type": "STRING", "description": "cinematic, linear, ease_in или ease_out"},
            },
            "required": ["x", "y", "z"],
        },
    },
    {
        "name": "frame_player",
        "description": "Поставить камеру на заданном расстоянии от игрока с нужной стороны, объективом на игрока.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "angle": {
                    "type": "STRING",
                    "description": "Сторона относительно взгляда игрока",
                    "enum": ["front", "back", "left", "right"],
                },
                "distance": {"type": "NUMBER", "description": "Расстояние по горизонтали в блоках (по умолчанию 6)"},
                "height": {"type": "NUMBER", "description": "Высота над ногами игрока в блоках (по умолчанию 2.5)"},
            },
        },
    },
    {
        "name": "orbit_player",
        "description": "Запустить плавный кинематографический облёт (орбиту) камеры вокруг игрока (себя или любого другого игрока рядом, камера динамически следует за целью!).",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "target": {"type": "STRING", "description": "Цель облёта: 'me' (текущий игрок, по умолчанию) или ник другого игрока рядом"},
                "radius": {"type": "NUMBER", "description": "Радиус орбиты в блоках (обычно 4..15, по умолчанию 6)"},
                "speed": {"type": "NUMBER", "description": "Скорость вращения в градусах/сек (обычно 15..35, по умолчанию 22)"},
                "height": {"type": "NUMBER", "description": "Высота камеры над игроком в блоках (обычно 1.5..6, по умолчанию 2.5)"},
            },
        },
    },
    {
        "name": "orbit_point",
        "description": "Запустить плавную орбиту камеры вокруг конкретных координат (постройки, точки интереса).",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "center_x": {"type": "NUMBER", "description": "Центр X"},
                "center_y": {"type": "NUMBER", "description": "Центр Y"},
                "center_z": {"type": "NUMBER", "description": "Центр Z"},
                "radius": {"type": "NUMBER", "description": "Радиус в блоках (по умолчанию 15)"},
                "speed": {"type": "NUMBER", "description": "Скорость в градусах/сек (по умолчанию 15)"},
                "height": {"type": "NUMBER", "description": "Высота над центром (по умолчанию 5)"},
            },
            "required": ["center_x", "center_y", "center_z"],
        },
    },
    {
        "name": "camera_preset_angle",
        "description": "Поставить камеру в быстрый кинематографический ракурс относительно игрока.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "angle": {
                    "type": "STRING",
                    "description": "Ракурс: front (спереди на лицо), back (сзади за спиной), side (сбоку профиль), top (сверху изометрия)",
                    "enum": ["front", "back", "side", "top"],
                }
            },
            "required": ["angle"],
        },
    },
    {
        "name": "set_fov",
        "description": "Изменить угол обзора / зум камеры (FOV от 15 до 120 градусов; 30-50 = кино-зум, 70 = стандарт, 90+ = широкий угол).",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "fov": {"type": "NUMBER", "description": "Целевой FOV (15..120)"},
                "duration": {"type": "NUMBER", "description": "Плавность в секундах (по умолчанию 0.8)"},
            },
            "required": ["fov"],
        },
    },
    {
        "name": "start_recording",
        "description": "Начать запись видео в OBS Studio и показать всплывающее уведомление-ачивку в Minecraft.",
        "parameters": {"type": "OBJECT", "properties": {}},
    },
    {
        "name": "stop_recording",
        "description": "Остановить запись видео в OBS Studio и показать уведомление-ачивку в Minecraft.",
        "parameters": {"type": "OBJECT", "properties": {}},
    },
    {
        "name": "apply_preset",
        "description": "Плавно перелететь к сохранённой точке-пресету по имени.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "name": {"type": "STRING", "description": "Название пресета"},
                "duration": {"type": "NUMBER", "description": "Длительность в секундах (по умолчанию 2.0)"},
            },
            "required": ["name"],
        },
    },
    {
        "name": "save_preset",
        "description": "Сохранить текущую позицию камеры как именованный пресет.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "name": {"type": "STRING", "description": "Короткое имя пресета (латиницей/цифрами)"},
                "description": {"type": "STRING", "description": "Описание ракурса"},
            },
            "required": ["name"],
        },
    },
    {
        "name": "pause_operator",
        "description": "Выключить свободную камеру и вернуть игрока в обычный режим игры от первого лица.",
        "parameters": {"type": "OBJECT", "properties": {}},
    },
    {
        "name": "pin_camera_here",
        "description": "Поставить камеру прямо там, где сейчас стоит игрок, с его направлением взгляда. Игрок дальше свободно ходит.",
        "parameters": {"type": "OBJECT", "properties": {}},
    },
    {
        "name": "peek_camera",
        "description": "Показать игроку быстрый предпросмотр кадра камеры на несколько секунд и автоматически вернуть обратно к игре.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "seconds": {"type": "NUMBER", "description": "Сколько секунд показывать превью (обычно 3..8, по умолчанию 4)"}
            },
        },
    },
    {
        "name": "show_toast",
        "description": "Показать всплывающее уведомление-ачивку «ИИ Оператор OBLIVION» в правом верхнем углу экрана игры.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "subtitle": {"type": "STRING", "description": "Короткий текст уведомления (до 45 символов)"}
            },
            "required": ["subtitle"],
        },
    },
    {
        "name": "set_shader",
        "description": "Переключить шейдерпак Iris (напр. 'Solas', 'Sildur' или 'none' чтобы выключить).",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "shaderpack": {"type": "STRING", "description": "Имя шейдерпака или 'none'"},
            },
            "required": ["shaderpack"],
        },
    },
    {
        "name": "replay_command",
        "description": "Открыть или отрендерить записанный повтор (.aiorec), либо запустить в нём облёт/пролёт по точкам.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "action": {
                    "type": "STRING",
                    "description": "play (открыть повтор), render (рендер в OBS), orbit (облёт в повторе), path (пролёт по ключам), stop (выйти на сервер)",
                    "enum": ["play", "render", "orbit", "path", "stop"],
                },
                "target": {"type": "STRING", "description": "Ник игрока для orbit ('me' или имя)"},
                "file": {"type": "STRING", "description": "Имя файла повтора или 'last'"},
            },
            "required": ["action"],
        },
    },
    {
        "name": "emergency_stop",
        "description": "Активировать СТОП-КРАН: экстренно остановить камеру, выключить Freecam и заблокировать команды.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "reason": {"type": "STRING", "description": "Причина остановки"}
            },
        },
    },
]


def _load_dotenv_into_dict() -> Dict[str, str]:
    values: Dict[str, str] = {}
    if ENV_FILE.exists():
        try:
            for raw_line in ENV_FILE.read_text(encoding="utf-8").splitlines():
                line = raw_line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                k, v = line.split("=", 1)
                values[k.strip()] = v.strip().strip('"').strip("'")
        except Exception:
            pass
    return values


def _is_chat_capable_model(model_id: str) -> bool:
    low = model_id.lower()
    if not (low.startswith("gemini-") or low.startswith("gemma-")):
        return False
    return not any(bad in low for bad in EXCLUDED_SUBSTRINGS)


class AiDirectorAgent:
    """
    Мультимодельный ИИ-режиссёр «ИИ Оператор OBLIVION» (Google Gemini + Gemma).
    Поддерживает:
      - Динамическую загрузку ВСЕХ доступных моделей с API-ключа (/v1beta/models)
      - Режим "auto" с автоматическим переключением (failover) и умным cooldown при 429/503/404/таймаутах
      - Ручной выбор любой конкретной модели из веб-панели или чата Minecraft (.ai model <имя|auto>)
    """

    def __init__(self):
        # Conversation history is kept per (source, player) so one user's prompts (or injected
        # text) never leak into another user's context. Bounded to avoid unbounded growth.
        self._histories: "OrderedDict[str, List[Dict[str, Any]]]" = OrderedDict()
        self._max_histories = 64
        self._max_history_turns = 12
        self._selected_model: str = "auto"
        self._last_used_model: str = PRIORITY_MODELS[0]
        self._discovered_models: List[Dict[str, str]] = []
        self._discovered_at: float = 0.0
        self._cooldown_until: Dict[str, float] = {}  # model_id -> unix timestamp

        # Начальный выбор модели из ENV / .env
        dotenv = _load_dotenv_into_dict()
        initial = (os.getenv("AI_MODEL") or dotenv.get("AI_MODEL") or "auto").strip()
        self._selected_model = initial or "auto"

    def _get_api_key(self) -> str:
        for env_name in ("GEMINI_API_KEY", "VERTEX_API_KEY", "GOOGLE_API_KEY"):
            val = os.getenv(env_name, "").strip()
            if val:
                return val
        dotenv = _load_dotenv_into_dict()
        for env_name in ("GEMINI_API_KEY", "VERTEX_API_KEY", "GOOGLE_API_KEY"):
            val = dotenv.get(env_name, "").strip()
            if val:
                return val
        return ""

    def is_configured(self) -> bool:
        return bool(self._get_api_key())

    def discover_models_sync(self, force: bool = False) -> List[Dict[str, str]]:
        now = time.time()
        if not force and self._discovered_models and (now - self._discovered_at) < 600.0:
            return self._discovered_models

        api_key = self._get_api_key()
        found_map: Dict[str, str] = {}

        if api_key:
            try:
                url = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100"
                req = urllib.request.Request(url, method="GET", headers={"x-goog-api-key": api_key})
                with urllib.request.urlopen(req, timeout=10.0) as resp:
                    data = json.loads(resp.read().decode("utf-8"))
                for m in data.get("models", []):
                    methods = m.get("supportedGenerationMethods") or []
                    if "generateContent" not in methods:
                        continue
                    mid = str(m.get("name", "")).replace("models/", "").strip()
                    if not mid or not _is_chat_capable_model(mid):
                        continue
                    display = str(m.get("displayName") or mid).strip()
                    found_map[mid] = display
            except Exception:
                pass

        # Если сеть недоступна или список пуст — используем проверенный fallback-набор
        if not found_map:
            for mid in PRIORITY_MODELS:
                found_map[mid] = mid

        # Сортируем: сначала модели из PRIORITY_MODELS в оптимальном порядке, затем остальные по алфавиту
        ordered: List[Dict[str, str]] = []
        seen = set()
        for mid in PRIORITY_MODELS:
            if mid in found_map:
                ordered.append({"id": mid, "name": found_map[mid]})
                seen.add(mid)
        for mid in sorted(found_map.keys()):
            if mid not in seen:
                ordered.append({"id": mid, "name": found_map[mid]})

        self._discovered_models = ordered
        self._discovered_at = now
        return ordered

    async def get_available_models(self, force_refresh: bool = False) -> List[Dict[str, Any]]:
        models = await asyncio.to_thread(self.discover_models_sync, force_refresh)
        now = time.time()
        out: List[Dict[str, Any]] = []
        for m in models:
            mid = m["id"]
            cd_left = max(0, int(self._cooldown_until.get(mid, 0.0) - now))
            out.append({
                "id": mid,
                "name": m["name"],
                "cooldown_sec": cd_left,
                "status": "cooldown" if cd_left > 0 else "ready",
            })
        return out

    def set_model(self, model_id: str) -> Dict[str, Any]:
        cleaned = (model_id or "auto").strip()
        if not cleaned or cleaned.lower() in ("auto", "all", "авто", "все"):
            self._selected_model = "auto"
            return {"success": True, "selected_model": "auto", "message": "Включён автовыбор по всем доступным моделям!"}

        # Разрешаем подстрочный поиск для удобства в чате Minecraft (например ".ai model 3.6")
        if self._discovered_models:
            exact = [m["id"] for m in self._discovered_models if m["id"].lower() == cleaned.lower()]
            if exact:
                cleaned = exact[0]
            else:
                partial = [m["id"] for m in self._discovered_models if cleaned.lower() in m["id"].lower()]
                if partial:
                    cleaned = partial[0]

        self._selected_model = cleaned
        # Сбрасываем cooldown при явном ручном выборе модели пользователем
        self._cooldown_until.pop(cleaned, None)
        return {"success": True, "selected_model": cleaned, "message": f"Активная модель: {cleaned}"}

    def get_status(self) -> Dict[str, Any]:
        return {
            "configured": self.is_configured(),
            "selected_model": self._selected_model,
            "model": self._last_used_model if self._selected_model == "auto" else self._selected_model,
            "models_count": len(self._discovered_models) or len(PRIORITY_MODELS),
            "history_length": sum(len(h) for h in self._histories.values()),
        }

    def clear_history(self):
        self._histories.clear()

    def _get_history(self, key: str) -> List[Dict[str, Any]]:
        hist = self._histories.get(key)
        if hist is None:
            hist = self._histories[key] = []
            while len(self._histories) > self._max_histories:
                self._histories.popitem(last=False)
        else:
            self._histories.move_to_end(key)
        return hist

    def _get_candidate_chain(self, override_model: Optional[str] = None) -> List[str]:
        all_discovered = [m["id"] for m in self.discover_models_sync()]
        chosen = (override_model or self._selected_model or "auto").strip()
        if not re.fullmatch(r"[A-Za-z0-9._-]{1,80}", chosen):
            chosen = "auto"
        now = time.time()

        # Формируем базовую цепочку
        base_chain: List[str] = []
        if chosen.lower() != "auto":
            base_chain.append(chosen)
        for mid in all_discovered:
            if mid not in base_chain:
                base_chain.append(mid)

        # Разделяем на "готовые сейчас" и "на cooldown" (чтобы сначала пробовать живые, но не падать, если все на cooldown)
        ready = [m for m in base_chain if self._cooldown_until.get(m, 0.0) <= now]
        cooling = [m for m in base_chain if self._cooldown_until.get(m, 0.0) > now]

        # Если выбрана конкретная модель — она всегда первая
        if chosen.lower() != "auto":
            ordered = [chosen] + [m for m in ready if m != chosen] + [m for m in cooling if m != chosen]
        else:
            ordered = ready + cooling

        # Ограничиваем до 8 попыток за один запрос, чтобы не зависать надолго
        return ordered[:8]

    def _mark_cooldown(self, model_id: str, seconds: float):
        self._cooldown_until[model_id] = time.time() + seconds

    @staticmethod
    def _clean_name(v) -> str:
        v = re.sub(r"[^A-Za-z0-9_]", "", str(v or ""))[:16]
        return v or "user"

    def _build_live_context(self, player_name: Optional[str] = None) -> str:
        st = camera_controller.get_status()
        pos = st.position
        px, py, pz = camera_controller.get_player_position()
        preset_strs = [
            f"{k}=({v.get('x', 0):.1f}, {v.get('y', 0):.1f}, {v.get('z', 0):.1f})"
            for k, v in list(config.presets.items())[:15]
        ]
        nearby_strs = [
            f"{p['name']}=({p['x']:.1f}, {p['y']:.1f}, {p['z']:.1f})"
            for p in (camera_controller.nearby_players or [])[:8]
        ]
        return (
            f"[Текущая телеметрия OBLIVION]\n"
            f"- Игрок: {self._clean_name(player_name)} на координатах ({px:.1f}, {py:.1f}, {pz:.1f}), yaw={camera_controller.player_yaw:.0f}°\n"
            f"- Игроки рядом: {', '.join(nearby_strs) if nearby_strs else 'никого рядом'}\n"
            f"- Поставленная камера: ({pos.x:.1f}, {pos.y:.1f}, {pos.z:.1f}), pitch={pos.pitch:.1f}, yaw={pos.yaw:.1f}, FOV={pos.fov:.0f}\n"
            f"- Режим: {st.mode.value}, Клиент подключён: {st.client_connected}, OBS подключён: {st.obs_connected}, Идёт запись: {st.is_recording}\n"
            f"- Последний кадр frame_player (angle, distance, height): {camera_controller.last_framing or 'нет'}\n"
            f"- Стоп-кран блокировка: {st.emergency_lock}\n"
            f"- Сохранённые точки/пресеты: {', '.join(preset_strs) if preset_strs else 'нет'}\n"
        )

    def _call_gemini_sync(
        self,
        contents: List[Dict[str, Any]],
        override_model: Optional[str] = None,
    ) -> Tuple[Optional[Dict[str, Any]], Optional[str], str, List[str]]:
        api_key = self._get_api_key()
        if not api_key:
            return None, "API-ключ GEMINI_API_KEY не задан (.env или переменные окружения Railway).", "", []

        chain = self._get_candidate_chain(override_model)
        tried: List[str] = []
        last_err = "Нет доступных моделей"

        for model in chain:
            tried.append(model)
            is_gemma = model.lower().startswith("gemma-")

            # Gemma не всегда поддерживает systemInstruction/tools так же, как Gemini -> безопасная сборка
            payload: Dict[str, Any] = {
                "contents": contents,
                "generationConfig": {
                    "temperature": 0.4,
                    "maxOutputTokens": 400,
                },
            }
            if not is_gemma:
                payload["systemInstruction"] = {"parts": [{"text": SYSTEM_INSTRUCTION}]}
                payload["tools"] = [{"functionDeclarations": TOOL_DECLARATIONS}]

            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            url = f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
            req = urllib.request.Request(
                url,
                data=body,
                headers={"Content-Type": "application/json", "x-goog-api-key": api_key},
                method="POST",
            )
            try:
                with urllib.request.urlopen(req, timeout=12.0) as resp:
                    data = json.loads(resp.read().decode("utf-8"))
                    self._last_used_model = model
                    return data, None, model, tried
            except urllib.error.HTTPError as e:
                raw_err = e.read().decode("utf-8", errors="replace")
                last_err = f"HTTP {e.code} ({model})"
                if e.code == 404:
                    self._mark_cooldown(model, 1800.0)  # модель отключена для новых ключей — пропускаем 30 мин
                    continue
                if e.code == 429:
                    self._mark_cooldown(model, 300.0)   # лимит квоты — пропускаем 5 мин
                    continue
                if e.code in (400, 500, 502, 503, 504):
                    self._mark_cooldown(model, 90.0)    # временная перегрузка / несовместимость tools
                    continue
                return None, last_err, model, tried
            except Exception as e:
                last_err = f"{model}: {type(e).__name__}"
                self._mark_cooldown(model, 90.0)
                continue

        return None, last_err, "", tried

    @staticmethod
    def _f(args: Dict[str, Any], key: str, default: float) -> float:
        """Parse a tool-call float; model output is untrusted. Raises ValueError on garbage/NaN/inf."""
        val = args.get(key)
        if val is None:
            return default
        f = float(val)
        if not math.isfinite(f):
            raise ValueError(f"non-finite {key}")
        return f

    @staticmethod
    def _sanitize_text(text: Any, max_len: int) -> str:
        """Strip Minecraft formatting codes (section sign) and control chars from model-supplied text."""
        t = re.sub(r"[\u00a7\u0000-\u001f\u007f-\u009f]", "", str(text or ""))
        return t.strip()[:max_len]

    async def _policy_gate(self, action: str, params: Dict[str, Any], caller_id: str) -> Optional[Dict[str, Any]]:
        ok, msg, _ = await policy_engine.validate_action(UserRole.AI_AGENT, caller_id, action, params)
        return None if ok else {"success": False, "message": msg}

    async def _execute_tool(self, name: str, args: Dict[str, Any], caller_id: str) -> Dict[str, Any]:
        if not isinstance(args, dict):
            args = {}
        try:
            return await self._execute_tool_inner(name, args, caller_id)
        except (ValueError, TypeError, OverflowError):
            return {"success": False, "message": f"Некорректные аргументы инструмента {name}"}

    def _resolve_path_point(self, spec: Any) -> Optional[Dict[str, Any]]:
        """Преобразует символическое имя точки ('point1', 'player', 'above_player', ник игрока, 'x,y,z') в 3D-точку."""
        px, py, pz = camera_controller.get_player_position()
        cam = camera_controller.status.position
        if isinstance(spec, dict) and "x" in spec and "y" in spec and "z" in spec:
            return {"x": float(spec["x"]), "y": float(spec["y"]), "z": float(spec["z"])}

        s = str(spec or "").strip()
        if not s:
            return None
        low = s.lower()

        # 1. Сохранённые пресеты (точное или нечувствительное к регистру совпадение)
        for pname, pdict in config.presets.items():
            if pname.lower() == low:
                return {
                    "x": float(pdict["x"]),
                    "y": float(pdict["y"]),
                    "z": float(pdict["z"]),
                    "pitch": pdict.get("pitch"),
                    "yaw": pdict.get("yaw"),
                    "fov": pdict.get("fov"),
                }

        # 2. Специальные ключевые слова
        if low in ("camera", "cam", "current_camera", "камера"):
            return {"x": float(cam.x), "y": float(cam.y), "z": float(cam.z)}
        if low in ("player", "me", "here", "игрок", "я"):
            # Чуть перед игроком на уровне глаз (+2.2 блока по высоте, 2.5 блока от игрока), чтобы не залететь внутрь головы!
            rad = math.radians(camera_controller.player_yaw)
            return {"x": px - math.sin(rad) * 2.5, "y": py + 2.2, "z": pz + math.cos(rad) * 2.5}
        if low in ("front_of_player", "front", "спереди"):
            rad = math.radians(camera_controller.player_yaw)
            return {"x": px - math.sin(rad) * 4.5, "y": py + 2.0, "z": pz + math.cos(rad) * 4.5}
        if low in ("above_player", "above", "top", "над_нами", "сверху"):
            return {"x": px, "y": py + 6.5, "z": pz}
        if low in ("other_player", "friend", "другой_игрок") and camera_controller.nearby_players:
            np = camera_controller.nearby_players[0]
            return {"x": float(np["x"]), "y": float(np["y"]) + 2.4, "z": float(np["z"])}

        # 3. Поиск по нику игрока рядом
        for np in (camera_controller.nearby_players or []):
            if np["name"].lower() == low or low in np["name"].lower():
                return {"x": float(np["x"]), "y": float(np["y"]) + 2.4, "z": float(np["z"])}

        # 4. Координаты строкой "x,y,z" или "x y z"
        nums = re.findall(r"-?\d+(?:\.\d+)?", s)
        if len(nums) >= 3:
            return {"x": float(nums[0]), "y": float(nums[1]), "z": float(nums[2])}
        return None

    async def _execute_tool_inner(self, name: str, args: Dict[str, Any], caller_id: str) -> Dict[str, Any]:
        f = self._f
        if name == "fly_path":
            raw_points = args.get("points") or []
            if not isinstance(raw_points, list):
                raw_points = [raw_points]
            resolved: List[Dict[str, Any]] = []
            for item in raw_points:
                pt = self._resolve_path_point(item)
                if pt is not None:
                    resolved.append(pt)
            # Если передана 1 точка — стартуем от текущей камеры!
            if len(resolved) == 1:
                cam = camera_controller.status.position
                resolved.insert(0, {"x": float(cam.x), "y": float(cam.y), "z": float(cam.z)})
            if len(resolved) < 2:
                return {"success": False, "message": "Не удалось распознать минимум 2 точки маршрута. Проверьте имена точек/игроков."}

            if bool(args.get("start_recording", False)):
                await camera_controller.start_recording(caller_role=UserRole.AI_AGENT, caller_id=caller_id)

            look_raw = str(args.get("look_at") or "player").strip()
            look_mode = "player"
            look_target = ""
            if look_raw.lower() in ("fixed", "none", "path"):
                look_mode = "fixed"
            elif look_raw.lower() not in ("player", "me", "self", ""):
                look_mode = "target"
                look_target = look_raw

            return await camera_controller.fly_path(
                points=resolved,
                duration=f(args, "duration", 4.5),
                look_at=look_mode,
                look_target=look_target,
                loop=bool(args.get("loop", False)),
                caller_role=UserRole.AI_AGENT,
                caller_id=caller_id,
            )

        if name == "save_point_here":
            raw_name = str(args.get("name", "point1")).strip()
            clean_name = re.sub(r"[^A-Za-z0-9_-]", "", raw_name)[:32] or "point1"
            await camera_controller.send_to_client({"type": "PIN_CAMERA"})
            return await camera_controller.save_preset(
                name=clean_name,
                description=self._sanitize_text(args.get("description", ""), 256),
                caller_role=UserRole.AI_AGENT,
                caller_id=caller_id,
                at_player=True,
                allow_overwrite_temp=True,
            )

        if name == "move_camera":
            return await camera_controller.move_camera(
                x=f(args, "x", 0.0),
                y=f(args, "y", 100.0),
                z=f(args, "z", 0.0),
                pitch=f(args, "pitch", 0.0) if args.get("pitch") is not None else None,
                yaw=f(args, "yaw", 0.0) if args.get("yaw") is not None else None,
                duration=f(args, "duration", 2.0),
                smoothing=str(args.get("smoothing", "cinematic"))[:32],
                look_at_player=bool(args.get("look_at_player", True)),
                caller_role=UserRole.AI_AGENT,
                caller_id=caller_id,
            )

        if name == "frame_player":
            angle = str(args.get("angle", "back"))
            offset = {"front": 0.0, "right": 90.0, "back": 180.0, "left": -90.0}.get(angle)
            if offset is None:
                raise ValueError("bad angle")
            distance = min(max(f(args, "distance", 6.0), 2.0), 64.0)
            height = min(max(f(args, "height", 2.5), -10.0), 40.0)
            px, py, pz = camera_controller.get_player_position()
            # Minecraft: yaw=0 смотрит в +Z, вектор взгляда = (-sin, cos)
            rad = math.radians(camera_controller.player_yaw + offset)
            x = px - math.sin(rad) * distance
            z = pz + math.cos(rad) * distance
            yaw = (camera_controller.player_yaw + offset + 360.0) % 360.0 - 180.0  # объектив на игрока
            pitch = math.degrees(math.atan2(height - 1.0, distance))  # целимся в корпус
            result = await camera_controller.move_camera(
                x=x, y=py + height, z=z, pitch=pitch, yaw=yaw, duration=2.0,
                smoothing="cinematic", caller_role=UserRole.AI_AGENT, caller_id=caller_id,
            )
            if result.get("success"):
                camera_controller.last_framing = (angle, distance, height)
            return result

        if name == "orbit_player":
            target = str(args.get("target") or "me").strip()
            px, py, pz = camera_controller.get_player_position()
            target_player = ""
            if target.lower() not in ("", "me", "self", "я", "меня"):
                for np in (camera_controller.nearby_players or []):
                    if np["name"].lower() == target.lower() or target.lower() in np["name"].lower():
                        px, py, pz = float(np["x"]), float(np["y"]), float(np["z"])
                        target_player = np["name"]
                        break
                if not target_player:
                    target_player = target
            return await camera_controller.start_orbit(
                center_x=px,
                center_y=py,
                center_z=pz,
                radius=f(args, "radius", 6.0),
                speed_deg_sec=f(args, "speed", 22.0),
                height_offset=f(args, "height", 2.5),
                follow_player=True,
                target_player=target_player,
                caller_role=UserRole.AI_AGENT,
                caller_id=caller_id,
            )

        if name == "orbit_point":
            return await camera_controller.start_orbit(
                center_x=f(args, "center_x", 0.0),
                center_y=f(args, "center_y", 100.0),
                center_z=f(args, "center_z", 0.0),
                radius=f(args, "radius", 15.0),
                speed_deg_sec=f(args, "speed", 15.0),
                height_offset=f(args, "height", 5.0),
                caller_role=UserRole.AI_AGENT,
                caller_id=caller_id,
            )

        if name == "camera_preset_angle":
            angle = str(args.get("angle", "back")).lower()
            if angle not in ("front", "back", "side", "top"):
                angle = "back"
            denied = await self._policy_gate("camera_preset_angle", {"angle": angle}, caller_id)
            if denied:
                return denied
            await camera_controller.send_to_client({"type": "PRESET_ANGLE", "angle": angle})
            return {"success": True, "message": f"Ракурс '{angle}' активирован"}

        if name == "set_fov":
            return await camera_controller.set_fov(
                fov=f(args, "fov", 70.0),
                duration=f(args, "duration", 0.8),
                caller_role=UserRole.AI_AGENT,
                caller_id=caller_id,
            )

        if name == "start_recording":
            return await camera_controller.start_recording(caller_role=UserRole.AI_AGENT, caller_id=caller_id)

        if name == "stop_recording":
            return await camera_controller.stop_recording(caller_role=UserRole.AI_AGENT, caller_id=caller_id)

        if name == "apply_preset":
            return await camera_controller.apply_preset(
                name=str(args.get("name", ""))[:64],
                duration=f(args, "duration", 2.0),
                caller_role=UserRole.AI_AGENT,
                caller_id=caller_id,
            )

        if name == "save_preset":
            # camera_controller.save_preset refuses to overwrite existing presets for the AI role
            return await camera_controller.save_preset(
                name=str(args.get("name", "shot"))[:64],
                description=self._sanitize_text(args.get("description", ""), 256),
                caller_role=UserRole.AI_AGENT,
                caller_id=caller_id,
            )

        if name == "pause_operator":
            denied = await self._policy_gate("pause_operator", {}, caller_id)
            if denied:
                return denied
            await camera_controller.send_to_client({"type": "PAUSE_OPERATOR"})
            return {"success": True, "message": "Камера отключена, возврат в обычный режим игры"}

        if name == "pin_camera_here":
            denied = await self._policy_gate("pin_camera_here", {}, caller_id)
            if denied:
                return denied
            await camera_controller.send_to_client({"type": "PIN_CAMERA"})
            return {"success": True, "message": "Камера поставлена на позиции игрока"}

        if name == "peek_camera":
            sec = max(1.0, min(15.0, f(args, "seconds", 4.0)))
            denied = await self._policy_gate("peek_camera", {"seconds": sec}, caller_id)
            if denied:
                return denied
            await camera_controller.send_to_client({"type": "PEEK_CAMERA", "seconds": sec})
            return {"success": True, "message": f"Показан предпросмотр кадра на {sec:.0f} сек"}

        if name == "show_toast":
            subtitle = self._sanitize_text(args.get("subtitle", ""), 45)
            if not subtitle:
                return {"success": False, "message": "Пустой текст уведомления"}
            denied = await self._policy_gate("show_toast", {"subtitle": subtitle}, caller_id)
            if denied:
                return denied
            # Plain text only: the client applies its own styling, no formatting codes from the model
            await camera_controller.send_to_client({
                "type": "TOAST",
                "title": "ИИ Оператор OBLIVION",
                "subtitle": subtitle,
            })
            return {"success": True, "message": f"Toast отправлен: {subtitle}"}

        if name == "set_shader":
            pack = self._sanitize_text(args.get("shaderpack", "none"), 64) or "none"
            return await camera_controller.set_shader(
                shaderpack=pack,
                caller_role=UserRole.AI_AGENT,
                caller_id=caller_id,
            )

        if name == "replay_command":
            act = str(args.get("action", "play")).lower()
            target = self._sanitize_text(args.get("target", "me"), 32) or "me"
            rfile = self._sanitize_text(args.get("file", "last"), 64) or "last"
            denied = await self._policy_gate("replay_command", {"action": act}, caller_id)
            if denied:
                return denied
            await camera_controller.send_to_client({
                "type": "REPLAY_ACTION",
                "action": act,
                "target": target,
                "file": rfile,
            })
            return {"success": True, "message": f"Команда повтора '{act}' отправлена"}

        if name == "emergency_stop":
            reason = self._sanitize_text(args.get("reason", "AI Director triggered emergency stop"), 200)
            # camera_controller gates this through policy (disabled for the AI role by default)
            return await camera_controller.emergency_stop(reason=reason, caller_role=UserRole.AI_AGENT, caller_id=caller_id)

        return {"success": False, "message": f"Неизвестный инструмент: {name}"}

    async def chat(
        self,
        prompt: str,
        player_name: Optional[str] = None,
        source: str = "web",
        override_model: Optional[str] = None,
    ) -> Dict[str, Any]:
        clean_prompt = (prompt or "").strip()
        if not clean_prompt:
            return {"success": False, "reply": "Пустой запрос.", "actions": []}

        # Встроенные быстрые команды управления моделями прямо из чата (.ai model / .ai models)
        low = clean_prompt.lower()
        if low in ("model", "models", "модель", "модели"):
            models = await self.get_available_models()
            top_names = ", ".join(m["id"] for m in models[:6])
            return {
                "success": True,
                "reply": f"Режим: {self._selected_model} (последняя: {self._last_used_model}). Доступно {len(models)} моделей: {top_names}... Переключить: .ai model <имя|auto>",
                "actions": [],
                "model": self._selected_model,
            }
        if low.startswith("model ") or low.startswith("модель "):
            target_m = clean_prompt.split(" ", 1)[1].strip()
            await self.get_available_models()
            res = self.set_model(target_m)
            return {
                "success": True,
                "reply": res["message"],
                "actions": [],
                "model": res["selected_model"],
            }

        if not self.is_configured():
            return {
                "success": False,
                "reply": "ИИ-агент не настроен: добавьте GEMINI_API_KEY в .env или переменные окружения Railway.",
                "actions": [],
            }

        caller_id = f"ai_director_{self._clean_name(source)}_{self._clean_name(player_name)}"
        context_block = self._build_live_context(player_name)
        user_content = {
            "role": "user",
            "parts": [{"text": f"{context_block}\nЗапрос пользователя: {clean_prompt}"}],
        }

        history = self._get_history(f"{self._clean_name(source)}:{self._clean_name(player_name)}")
        contents: List[Dict[str, Any]] = list(history[-self._max_history_turns:])
        contents.append(user_content)

        executed_actions: List[Dict[str, Any]] = []
        used_model = self._last_used_model
        tried_models: List[str] = []
        final_reply = ""

        # До 4 итераций function calling
        for _ in range(4):
            resp_json, err, used_model, tried = await asyncio.to_thread(
                self._call_gemini_sync, contents, override_model
            )
            tried_models = tried
            if err or not resp_json:
                return {
                    "success": False,
                    "reply": f"Ошибка ИИ-агента: {err}",
                    "actions": executed_actions,
                    "model": used_model,
                    "tried_models": tried_models,
                }

            candidates = resp_json.get("candidates") or []
            if not candidates:
                return {
                    "success": False,
                    "reply": "Модель не вернула ответ.",
                    "actions": executed_actions,
                    "model": used_model,
                    "tried_models": tried_models,
                }

            model_content = candidates[0].get("content") or {}
            parts = model_content.get("parts") or []
            contents.append({"role": "model", "parts": parts})

            function_calls = [p["functionCall"] for p in parts if isinstance(p, dict) and "functionCall" in p]
            text_parts = [p.get("text", "") for p in parts if isinstance(p, dict) and "text" in p]

            if not function_calls:
                final_reply = "".join(text_parts).strip()
                break

            response_parts: List[Dict[str, Any]] = []
            for fc in function_calls[:5]:
                fn_name = fc.get("name", "")
                fn_args = fc.get("args") or {}
                tool_res = await self._execute_tool(fn_name, fn_args, caller_id)
                executed_actions.append({
                    "tool": fn_name,
                    "args": fn_args,
                    "result": tool_res,
                })
                response_parts.append({
                    "functionResponse": {
                        "name": fn_name,
                        "response": tool_res,
                    }
                })

            contents.append({"role": "user", "parts": response_parts})

        if not final_reply:
            if executed_actions:
                names = ", ".join(a["tool"] for a in executed_actions)
                final_reply = f"Выполнено: {names}."
            else:
                final_reply = "Готово!"

        history.append({"role": "user", "parts": [{"text": clean_prompt}]})
        history.append({"role": "model", "parts": [{"text": final_reply}]})
        if len(history) > self._max_history_turns * 2:
            del history[:-(self._max_history_turns * 2)]

        return {
            "success": True,
            "reply": final_reply,
            "actions": executed_actions,
            "model": used_model,
            "tried_models": tried_models,
        }


ai_director = AiDirectorAgent()
