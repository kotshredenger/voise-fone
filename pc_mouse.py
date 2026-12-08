"""Управление мышью на ПК для вкладки «Мышь» в телефоне. Только Windows, без установки пакетов.

Телефон шлёт POST /api/mouse с JSON, лаунчер передаёт его тело в handle(data):
  {"dx": 12, "dy": -5}                    сдвиг курсора на пиксели
  {"button": "left", "state": "down"}     нажать кнопку ("left" или "right")
  {"button": "left", "state": "up"}       отпустить кнопку
handle() возвращает словарь для JSON-ответа: {"ok": True} либо {"ok": False, "error": "..."}.
"""
import ctypes

MOVE, LEFT_DOWN, LEFT_UP, RIGHT_DOWN, RIGHT_UP = 0x0001, 0x0002, 0x0004, 0x0008, 0x0010
LIMIT = 2000  # за один запрос больше не двигаем: защита от случайных скачков

_BUTTONS = {("left", "down"): LEFT_DOWN, ("left", "up"): LEFT_UP,
            ("right", "down"): RIGHT_DOWN, ("right", "up"): RIGHT_UP}


def _event(flags, dx=0, dy=0):
    ctypes.windll.user32.mouse_event(flags, dx, dy, 0, 0)


def handle(data):
    try:
        if "button" in data:
            flag = _BUTTONS.get((str(data.get("button")), str(data.get("state"))))
            if flag is None:
                return {"ok": False, "error": "неизвестная кнопка"}
            _event(flag)
            return {"ok": True}
        dx = max(-LIMIT, min(LIMIT, int(data.get("dx", 0))))
        dy = max(-LIMIT, min(LIMIT, int(data.get("dy", 0))))
        if dx or dy:
            _event(MOVE, dx, dy)
        return {"ok": True}
    except (TypeError, ValueError):
        return {"ok": False, "error": "неверные данные"}
