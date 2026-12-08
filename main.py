"""Голосовой лаунчер: приложение для телефона. Подключается к лаунчеру на ПК по QR-коду,
удерживаешь кнопку и говоришь: звук уходит на ПК, там распознаётся и выполняется команда."""
import json
import math
import os
import queue
import threading
import time

from kivy.app import App
from kivy.clock import Clock
from kivy.core.window import Window
from kivy.graphics import Color, Ellipse, RoundedRectangle
from kivy.metrics import dp, sp
from kivy.uix.behaviors import ButtonBehavior
from kivy.uix.boxlayout import BoxLayout
from kivy.uix.button import Button
from kivy.uix.gridlayout import GridLayout
from kivy.uix.label import Label
from kivy.uix.screenmanager import NoTransition, Screen, ScreenManager
from kivy.uix.scrollview import ScrollView
from kivy.uix.textinput import TextInput
from kivy.utils import platform

import vlclient

BG = (0.094, 0.094, 0.145, 1)
SURFACE = (0.176, 0.18, 0.28, 1)
ACCENT = (0.48, 0.55, 1, 1)
FG = (0.91, 0.91, 0.96, 1)
MUTED = (0.6, 0.61, 0.72, 1)
OK = (0.49, 0.88, 0.63, 1)
BAD = (1, 0.45, 0.5, 1)
REC = (0.9, 0.3, 0.35, 1)
RATE = 16000
MIN_BYTES = int(RATE * 2 * 0.3)  # короче 0,3 секунды считаем случайным касанием
MAX_BYTES = RATE * 2 * 28  # ПК принимает до 30 секунд записи; команды короче, лишнее отрезаем

if platform == "android":
    from jnius import autoclass


def label(text="", size=15, color=FG, height=None, halign="left", **kw):
    lb = Label(text=text, font_size=sp(size), color=color, halign=halign, valign="middle", **kw)
    lb.bind(width=lambda w, v: setattr(w, "text_size", (v, None)))
    if height is not None:
        lb.size_hint_y = None
        lb.height = dp(height)
    else:
        lb.bind(texture_size=lambda w, s: setattr(w, "height", s[1]))
        lb.size_hint_y = None
    return lb


def button(text, on_release, color=SURFACE, height=56):
    b = Button(text=text, size_hint_y=None, height=dp(height), font_size=sp(16),
               background_normal="", background_color=color, color=FG if color == SURFACE else (0.06, 0.07, 0.16, 1))
    b.bind(on_release=lambda *_: on_release())
    return b


DARK = (0.06, 0.07, 0.16, 1)


def tab_bar(app, active):
    """Нижняя панель вкладок: «Команды» и «Мышь»."""
    bar = BoxLayout(size_hint_y=None, height=dp(52), spacing=dp(8))
    for name, text in (("main", "Команды"), ("mouse", "Мышь")):
        on = name == active
        b = Button(text=text, font_size=sp(16), background_normal="",
                   background_color=ACCENT if on else SURFACE, color=DARK if on else FG)
        b.bind(on_release=lambda *_, n=name: app.open_tab(n))
        bar.add_widget(b)
    return bar


class PttButton(ButtonBehavior, Label):
    """Большая круглая кнопка: пока держишь, идёт запись."""

    def __init__(self, **kw):
        super().__init__(**kw)
        self.enabled = True
        self.recording = False
        self.halign = "center"
        self.valign = "middle"
        self.font_size = sp(18)
        self.bind(pos=self.redraw, size=self.redraw, state=self.redraw, size_hint=self.redraw)
        self.bind(size=lambda w, s: setattr(w, "text_size", (s[0] * 0.6, None)))
        self.redraw()

    def set_look(self, enabled=None, recording=None):
        if enabled is not None:
            self.enabled = enabled
        if recording is not None:
            self.recording = recording
        self.redraw()

    def redraw(self, *_):
        self.canvas.before.clear()
        with self.canvas.before:
            if not self.enabled:
                Color(0.3, 0.31, 0.45, 1)
            elif self.recording or self.state == "down":
                Color(*REC)
            else:
                Color(*ACCENT)
            d = min(self.width, self.height)
            Ellipse(pos=(self.center_x - d / 2, self.center_y - d / 2), size=(d, d))


class PairScreen(Screen):
    def __init__(self, app, **kw):
        super().__init__(**kw)
        self.app = app
        root = BoxLayout(orientation="vertical", padding=dp(20), spacing=dp(12))
        root.add_widget(label("Голосовой лаунчер", 24, FG, 48))
        root.add_widget(label("На ПК открой лаунчер → Настройки → «Телефон» → «Подключить телефон…», "
                              "потом нажми кнопку ниже и наведи камеру на QR-код.", 15, MUTED))
        root.add_widget(button("Сканировать QR-код", self.app.scan_qr, ACCENT, 64))
        root.add_widget(label("Если сканер не работает, введи адрес и код вручную (они написаны под QR на ПК):",
                              14, MUTED))
        self.addr = TextInput(hint_text="Адрес ПК, например 192.168.1.5:38920", multiline=False,
                              size_hint_y=None, height=dp(48), font_size=sp(16), write_tab=False)
        self.code = TextInput(hint_text="Код (8 цифр)", multiline=False, input_filter="int",
                              size_hint_y=None, height=dp(48), font_size=sp(16), write_tab=False)
        root.add_widget(self.addr)
        root.add_widget(self.code)
        root.add_widget(button("Подключиться", self.manual, SURFACE, 52))
        self.status = label("", 15, MUTED)
        root.add_widget(self.status)
        root.add_widget(Label())  # пустое место снизу
        self.add_widget(root)

    def manual(self):
        parsed = vlclient.parse_address(self.addr.text)
        if not parsed or not self.code.text.strip():
            self.show("Введи адрес и код", BAD)
            return
        self.app.pair([parsed[0]], parsed[1], self.code.text.strip())

    def show(self, text, color=MUTED):
        self.status.text = text
        self.status.color = color


class MainScreen(Screen):
    def __init__(self, app, **kw):
        super().__init__(**kw)
        self.app = app
        self.busy = False
        self.connected = False
        self.rec = None
        self.pc = None
        root = BoxLayout(orientation="vertical", padding=dp(14), spacing=dp(8))

        top = BoxLayout(size_hint_y=None, height=dp(44), spacing=dp(8))
        self.title = label("ПК", 18, FG, 44)
        top.add_widget(self.title)
        b_forget = Button(text="Отключить", size_hint=(None, 1), width=dp(110), font_size=sp(14),
                          background_normal="", background_color=SURFACE, color=FG)
        b_forget.bind(on_release=lambda *_: self.app.forget())
        top.add_widget(b_forget)
        root.add_widget(top)
        self.status = label("", 14, MUTED, 24)
        root.add_widget(self.status)

        self.ptt = PttButton(text="Удерживай и говори", size_hint=(1, None), height=dp(230))
        self.ptt.bind(on_press=self.ptt_down, on_release=self.ptt_up)
        root.add_widget(self.ptt)

        self.heard = label("", 16, FG, 28, halign="center")
        self.result = label("", 15, MUTED, 40, halign="center")
        root.add_widget(self.heard)
        root.add_widget(self.result)

        self.retry = button("Подключиться заново", self.reload, SURFACE, 48)
        self.retry.opacity = 0
        self.retry.disabled = True
        root.add_widget(self.retry)

        self.scroll = ScrollView(do_scroll_x=False)
        self.grid = GridLayout(cols=1, size_hint_y=None, spacing=dp(8), padding=(0, dp(4)))
        self.grid.bind(minimum_height=self.grid.setter("height"))
        self.scroll.add_widget(self.grid)
        root.add_widget(self.scroll)
        root.add_widget(tab_bar(app, "main"))
        self.add_widget(root)

    # ----- состояние -----
    def set_status(self, text, color=MUTED):
        self.status.text = text
        self.status.color = color

    def set_result(self, heard, text, ok):
        self.heard.text = heard
        self.result.text = text
        self.result.color = OK if ok else BAD

    def set_connected(self, on, retry=False):
        self.connected = on
        self.ptt.set_look(enabled=on and not self.busy)
        self.retry.opacity = 1 if retry else 0
        self.retry.disabled = not retry

    def set_busy(self, on):
        self.busy = on
        self.ptt.set_look(enabled=self.connected and not on)

    # ----- подключение и список команд -----
    def start(self, pc):
        self.pc = pc
        self.title.text = pc.state.get("name") or "ПК"
        self.grid.clear_widgets()
        self.set_result("", "", True)
        self.reload()

    def reload(self):
        if not self.pc:
            return
        self.set_connected(False)
        self.set_status("Подключение…")
        threading.Thread(target=self._load, daemon=True).start()

    def _load(self):
        try:
            self.pc.connect()
            data = self.pc.commands()
        except vlclient.ClientError as e:
            if e.code == 401:
                Clock.schedule_once(lambda dt: self.app.dropped("ПК забыл этот телефон: подключи его заново"))
            else:
                Clock.schedule_once(lambda dt: self._failed(str(e)))
            return
        self.app.save_pc()
        Clock.schedule_once(lambda dt: self._loaded(data))

    def _failed(self, text):
        self.set_status(text, BAD)
        self.set_connected(False, retry=True)

    def _loaded(self, data):
        self.title.text = data.get("name") or self.title.text
        self.set_status("Подключено", OK)
        self.set_connected(True)
        self.grid.clear_widgets()
        for g in data.get("groups", []):
            self.grid.add_widget(label(g["name"], 13, MUTED, 26))
            rows = GridLayout(cols=2, size_hint_y=None, spacing=dp(8))
            rows.bind(minimum_height=rows.setter("height"))
            for c in g["commands"]:
                b = Button(text=c["phrase"], size_hint_y=None, height=dp(52), font_size=sp(14),
                           background_normal="", background_color=SURFACE, color=FG, halign="center")
                b.bind(width=lambda w, v: setattr(w, "text_size", (v - dp(12), None)))
                b.bind(on_release=lambda w, cid=c["id"], ph=c["phrase"]: self.run_command(cid, ph))
                rows.add_widget(b)
            self.grid.add_widget(rows)

    # ----- кнопки команд -----
    def run_command(self, cmd_id, phrase):
        if self.busy or not self.connected:
            return
        self.set_busy(True)
        self.set_result("", "Выполняю…", True)

        def work():
            try:
                res = self.pc.run(cmd_id, phrase)
                out = (phrase, res.get("message", ""), bool(res.get("ok")))
            except vlclient.ClientError as e:
                out = (phrase, str(e), False)
            Clock.schedule_once(lambda dt: self._finish(*out))

        threading.Thread(target=work, daemon=True).start()

    def _finish(self, heard, text, ok):
        self.set_busy(False)
        self.set_result(heard, text, ok)

    # ----- push-to-talk -----
    def ptt_down(self, *_):
        if not self.connected or self.busy or self.rec is not None:
            return
        if platform != "android":
            self.set_result("", "Запись голоса работает только на телефоне", False)
            return
        try:
            rec = autoclass("org.vlauncher.phone.Recorder")()
            if not rec.start(self.app.rec_path):
                self.set_result("", "Микрофон не открылся: проверь разрешение на запись звука", False)
                return
        except Exception as e:
            self.set_result("", f"Запись не началась: {e}", False)
            return
        self.rec = rec
        self.ptt.set_look(recording=True)
        self.ptt.text = "Говори…"
        self.set_result("", "", True)

    def ptt_up(self, *_):
        if self.rec is None:
            return
        Clock.schedule_once(self._stop_rec, 0.2)  # небольшой «хвост», чтобы не обрезать конец фразы

    def _stop_rec(self, _dt):
        rec, self.rec = self.rec, None
        self.ptt.set_look(recording=False)
        self.ptt.text = "Удерживай и говори"
        if rec is None:
            return
        try:
            size = int(rec.stop())
            peak = int(rec.getPeak())
        except Exception as e:
            self.set_result("", f"Запись не завершилась: {e}", False)
            return
        if size < MIN_BYTES:
            self.set_result("", "Слишком коротко: держи кнопку, пока говоришь", False)
            return
        if peak < 300:
            self.set_result("", "Микрофон ничего не слышит: проверь разрешение и громкость", False)
            return
        try:
            with open(self.app.rec_path, "rb") as f:
                pcm = f.read(MAX_BYTES)
        except OSError as e:
            self.set_result("", f"Запись не прочиталась: {e}", False)
            return
        self.set_busy(True)
        self.set_result("", "Распознаю на ПК…", True)

        def work():
            try:
                res = self.pc.voice(pcm, RATE)
                heard = f"«{res['heard']}»" if res.get("heard") else ""
                out = (heard, res.get("message", ""), bool(res.get("ok")))
            except vlclient.ClientError as e:
                out = ("", str(e), False)
            Clock.schedule_once(lambda dt: self._finish(*out))

        threading.Thread(target=work, daemon=True).start()


class TouchPad(Label):
    """Область, которую надо держать: пока палец на ней, телефон двигает курсор."""

    def __init__(self, on_down, on_up, on_move=None, **kw):
        super().__init__(**kw)
        self.active = False
        self.on_down_cb = on_down
        self.on_up_cb = on_up
        self.on_move_cb = on_move
        self.color = FG
        self.halign = "center"
        self.valign = "middle"
        self.font_size = sp(18)
        self.bind(pos=self.redraw, size=self.redraw)
        self.bind(size=lambda w, s: setattr(w, "text_size", (s[0] * 0.8, None)))
        self.redraw()

    def redraw(self, *_):
        self.canvas.before.clear()
        with self.canvas.before:
            Color(*(ACCENT if self.active else SURFACE))
            RoundedRectangle(pos=self.pos, size=self.size, radius=[dp(18)])
        self.color = DARK if self.active else FG

    def on_touch_down(self, touch):
        if self.collide_point(*touch.pos) and not self.active:
            touch.grab(self)
            self.active = True
            self.redraw()
            self.on_down_cb()
            return True
        return super().on_touch_down(touch)

    def on_touch_move(self, touch):
        if touch.grab_current is self:
            if self.on_move_cb is not None:
                self.on_move_cb(touch.dx, touch.dy)
            return True
        return super().on_touch_move(touch)

    def on_touch_up(self, touch):
        if touch.grab_current is self:
            touch.ungrab(self)
            self.active = False
            self.redraw()
            self.on_up_cb()
            return True
        return super().on_touch_up(touch)


class ScrollStrip(Label):
    """Полоса «колёсико»: проводишь пальцем вверх или вниз, на ПК крутится колёсико мыши."""

    def __init__(self, on_notch, **kw):
        super().__init__(**kw)
        self.on_notch_cb = on_notch
        self.active = False
        self.acc = 0.0
        self.step = dp(26)  # на столько пикселей движения пальца приходится один щелчок
        self.color = FG
        self.halign = "center"
        self.valign = "middle"
        self.font_size = sp(14)
        self.bind(pos=self.redraw, size=self.redraw)
        self.bind(size=lambda w, s: setattr(w, "text_size", (s[0] - dp(8), None)))
        self.redraw()

    def redraw(self, *_):
        self.canvas.before.clear()
        with self.canvas.before:
            Color(*(ACCENT if self.active else SURFACE))
            RoundedRectangle(pos=self.pos, size=self.size, radius=[dp(18)])
        self.color = DARK if self.active else FG

    def on_touch_down(self, touch):
        if self.collide_point(*touch.pos) and not self.active:
            touch.grab(self)
            self.active = True
            self.acc = 0.0
            self.redraw()
            return True
        return super().on_touch_down(touch)

    def on_touch_move(self, touch):
        if touch.grab_current is self:
            self.acc += touch.dy  # у Kivy ось y направлена вверх: палец вверх = плюс
            n = int(self.acc / self.step)
            if n:
                self.acc -= n * self.step
                self.on_notch_cb(n)
            return True
        return super().on_touch_move(touch)

    def on_touch_up(self, touch):
        if touch.grab_current is self:
            touch.ungrab(self)
            self.active = False
            self.redraw()
            return True
        return super().on_touch_up(touch)


class MouseScreen(Screen):
    """Вкладка «Мышь»: ЛКМ и ПКМ сверху, ниже область, пока держишь её, курсор двигается наклоном телефона."""
    GAIN = 200  # пикселей на радиан при скорости 1; реальная скорость = GAIN * скорость
    TABLE_GAIN = 12  # режим «по столу»: пикселей на сантиметр при скорости 1
    CAMERA_GAIN = 5  # режим «камера»: пикселей курсора на точку кадра (80 точек по длинной стороне) при скорости 1
    # Режим «камера»: начальные значения переключателей из панели настроек (дальше помнится выбор пользователя)
    CAMERA_OPTS = {
        "legacy": True,        # True: слежение первой версии (один блок, кадр 60 точек), False: новое (сетка из 20 блоков)
        "high_fps": False,     # до 60 кадров/с вместо 30
        "manual_exp": False,   # короткая выдержка 1/200 с + ISO вместо автоэкспозиции (меньше смаза, больше шума)
        "fixed_focus": False,  # фиксированный фокус 30 см вместо автофокуса
        "stab_off": False,     # выключить стабилизацию камеры, она прячет движение телефона
        "smooth": False,       # сглаживание шага между кадрами (плавнее, но с задержкой около 40 мс)
    }
    CAM_OPT_TITLES = (
        ("legacy", "Слежение", "старое", "новое"),
        ("high_fps", "Кадры в секунду", "до 60", "30"),
        ("manual_exp", "Выдержка", "короткая", "авто"),
        ("fixed_focus", "Фокус", "фиксированный", "авто"),
        ("stab_off", "Стабилизация", "выключена", "как есть"),
        ("smooth", "Сглаживание", "вкл", "выкл"),
    )
    CAMERA_ACCEL = 0.0  # режим «камера»: на сколько усиливается быстрое движение (0: курсор линейный, 0.8: до 1.8 раза)
    CAMERA_SMOOTH = 0.04  # режим «камера», если включено сглаживание: сек, за которые шаг кадра растекается по тикам
    CAMERA_V_LO = 10.0  # точек кадра в секунду: медленнее этого усиления нет (точное наведение)
    CAMERA_V_HI = 70.0  # точек кадра в секунду: быстрее этого усиление полное
    MODES = ("motion", "camera", "table", "finger")
    DEFAULTS = {"speed": 5, "inv_x": False, "inv_y": False, "inv_wheel": False}
    CAMERA_ERRORS = {
        "no_permission": "Нет доступа к камере: разреши её в настройках Android для этого приложения",
        "no_camera": "На телефоне не нашлась задняя камера",
        "no_size": "Камера не даёт подходящий размер кадра",
        "open_failed": "Камера не открылась",
        "session_failed": "Камера не запустилась: возможно, её занимает другое приложение",
        "disconnected": "Камера отключилась: её занято другим приложением",
    }

    def __init__(self, app, **kw):
        super().__init__(**kw)
        self.app = app
        cfg = app.load_mouse()
        self.mode = cfg.get("mode") if cfg.get("mode") in self.MODES else "motion"
        self.panel_open = bool(cfg.get("panel_open", False))  # панель настроек под областью: свёрнута, пока не откроешь
        self.cam_opts = dict(self.CAMERA_OPTS)
        saved_opts = cfg.get("cam_opts")
        if isinstance(saved_opts, dict):
            for k in self.cam_opts:
                if k in saved_opts:
                    self.cam_opts[k] = bool(saved_opts[k])
        self.mode_cfg = self.read_mode_cfg(cfg)  # у каждого режима свои скорость и инверсии
        self.speed, self.inv_x, self.inv_y, self.inv_wheel = 5, False, False, False
        self.apply_mode_cfg()
        self.hint = ""
        self.tick_n = 0
        self.motion = None
        self.tilt = False  # True, если гироскопа нет и курсор ведёт наклон телефона
        self.alive = False
        self.gen = 0
        self.pad_active = False
        self.cam_buf = [0.0, 0.0]  # движение, ещё не отданное курсору (сглаживание между кадрами)
        self.cam_speed = 0.0  # сглаженная скорость движения в режиме «камера», точек кадра в секунду
        self.pending = [0.0, 0.0]
        self.lock = threading.Lock()
        self.events = queue.Queue()
        self.held = set()
        self.tick_event = None
        self.last_msg = ""

        root = BoxLayout(orientation="vertical", padding=dp(14), spacing=dp(8))

        buttons = BoxLayout(size_hint_y=None, height=dp(84), spacing=dp(10))
        buttons.add_widget(self.mouse_button("ЛКМ", "left"))
        buttons.add_widget(self.mouse_button("ПКМ", "right"))
        root.add_widget(buttons)

        self.status = label("", 14, MUTED, 24)
        root.add_widget(self.status)

        pad_row = BoxLayout(spacing=dp(8))
        self.pad = TouchPad(self.pad_down, self.pad_up, on_move=self.pad_move,
                            text="Зажми здесь и води телефоном", size_hint=(1, 1))
        self.strip = ScrollStrip(self.wheel_event, text="Колёсико\n\nводи пальцем вверх и вниз",
                                 size_hint=(None, 1), width=dp(84))
        pad_row.add_widget(self.pad)
        pad_row.add_widget(self.strip)
        root.add_widget(pad_row)

        self.root_box = root
        self.toggle_bar = Button(font_size=sp(13), size_hint_y=None, height=dp(34), background_normal="",
                                 background_color=SURFACE, color=MUTED)
        self.toggle_bar.bind(on_release=lambda *_: self.toggle_panel())
        root.add_widget(self.toggle_bar)
        self.panel = BoxLayout(orientation="vertical", spacing=dp(8), size_hint_y=None)

        speed_row = BoxLayout(size_hint_y=None, height=dp(48), spacing=dp(8))
        minus = Button(text="−", size_hint=(None, 1), width=dp(64), font_size=sp(22),
                       background_normal="", background_color=SURFACE, color=FG)
        plus = Button(text="+", size_hint=(None, 1), width=dp(64), font_size=sp(22),
                      background_normal="", background_color=SURFACE, color=FG)
        minus.bind(on_release=lambda *_: self.change_speed(-1))
        plus.bind(on_release=lambda *_: self.change_speed(1))
        self.speed_label = label("", 15, FG, 48, halign="center")
        speed_row.add_widget(minus)
        speed_row.add_widget(self.speed_label)
        speed_row.add_widget(plus)
        self.panel.add_widget(speed_row)

        inv_row = BoxLayout(size_hint_y=None, height=dp(44), spacing=dp(8))
        self.b_inv_x = Button(font_size=sp(13), background_normal="", background_color=SURFACE, color=FG)
        self.b_inv_y = Button(font_size=sp(13), background_normal="", background_color=SURFACE, color=FG)
        self.b_inv_x.bind(on_release=lambda *_: self.toggle_inv("x"))
        self.b_inv_y.bind(on_release=lambda *_: self.toggle_inv("y"))
        inv_row.add_widget(self.b_inv_x)
        inv_row.add_widget(self.b_inv_y)
        self.panel.add_widget(inv_row)

        mode_row = BoxLayout(size_hint_y=None, height=dp(44), spacing=dp(8))
        self.b_mode = Button(font_size=sp(13), background_normal="", background_color=SURFACE, color=FG)
        self.b_inv_w = Button(font_size=sp(13), background_normal="", background_color=SURFACE, color=FG)
        self.b_mode.bind(on_release=lambda *_: self.change_mode())
        self.b_inv_w.bind(on_release=lambda *_: self.toggle_inv("w"))
        mode_row.add_widget(self.b_mode)
        mode_row.add_widget(self.b_inv_w)
        self.panel.add_widget(mode_row)


        self.cam_box = GridLayout(cols=2, spacing=dp(8), size_hint_y=None, height=dp(44) * 3 + dp(8) * 2)
        self.cam_buttons = {}
        for key, *_ in self.CAM_OPT_TITLES:
            b = Button(font_size=sp(13), background_normal="", background_color=SURFACE, color=FG)
            b.bind(on_release=lambda *_, k=key: self.toggle_cam_opt(k))
            self.cam_buttons[key] = b
            self.cam_box.add_widget(b)
        # self.panel добавляется в root только когда открыта (см. layout_panel): скрытая панель не должна лежать на экране

        root.add_widget(tab_bar(app, "mouse"))
        self.add_widget(root)
        self.refresh_settings()

    def mouse_button(self, text, name):
        b = Button(text=text, font_size=sp(20), background_normal="", background_down="",
                   background_color=SURFACE, color=FG, always_release=True)
        b.bind(state=lambda w, st: (setattr(w, "background_color", ACCENT if st == "down" else SURFACE),
                                    setattr(w, "color", DARK if st == "down" else FG)))
        b.bind(on_press=lambda *_: self.button_event(name, True),
               on_release=lambda *_: self.button_event(name, False))
        return b

    # ----- настройки -----
    def toggle_panel(self):
        self.panel_open = not self.panel_open
        self.refresh_settings()
        self.save()

    def toggle_cam_opt(self, key):
        self.cam_opts[key] = not self.cam_opts[key]
        self.refresh_settings()
        self.save()
        if self.alive and self.mode == "camera":
            self.stop()  # камера читает настройки при запуске
            self.start()

    def layout_panel(self):
        """Показывает или сворачивает панель настроек; параметры камеры видны только в режиме «камера»."""
        want_cam = self.mode == "camera"
        if want_cam and self.cam_box.parent is None:
            self.panel.add_widget(self.cam_box)
        elif not want_cam and self.cam_box.parent is not None:
            self.panel.remove_widget(self.cam_box)
        if self.panel_open:
            kids = list(self.panel.children)
            self.panel.height = sum(c.height for c in kids) + dp(8) * max(0, len(kids) - 1)
            if self.panel.parent is None:
                self.root_box.add_widget(self.panel, index=1)  # между полосой «Настройки» и вкладками внизу
        elif self.panel.parent is not None:
            self.root_box.remove_widget(self.panel)
        self.toggle_bar.text = "Настройки: скрыть" if self.panel_open else "Настройки: показать"

    def refresh_settings(self):
        self.speed_label.text = f"Скорость: {self.speed}"
        self.b_inv_x.text = "Влево-вправо: " + ("наоборот" if self.inv_x else "обычно")
        self.b_inv_y.text = "Вверх-вниз: " + ("наоборот" if self.inv_y else "обычно")
        self.b_inv_w.text = "Колёсико: " + ("наоборот" if self.inv_wheel else "как в телефоне")
        titles = {"motion": "наклон" if self.tilt else "гироскоп", "camera": "камера",
                  "table": "по столу (опыт)", "finger": "палец"}
        self.b_mode.text = "Режим: " + titles[self.mode]
        for key, title, on_text, off_text in self.CAM_OPT_TITLES:
            on = self.cam_opts[key]
            b = self.cam_buttons[key]
            b.text = f"{title}: {on_text if on else off_text}"
            b.background_color = ACCENT if on else SURFACE
            b.color = DARK if on else FG
        self.layout_panel()

    def change_speed(self, d):
        self.speed = min(10, max(1, self.speed + d))
        self.refresh_settings()
        self.save()

    def toggle_inv(self, axis):
        if axis == "x":
            self.inv_x = not self.inv_x
        elif axis == "w":
            self.inv_wheel = not self.inv_wheel
        else:
            self.inv_y = not self.inv_y
        self.refresh_settings()
        self.save()

    def read_mode_cfg(self, cfg):
        """Настройки каждого режима отдельно. Старый файл без режимов отдаётся режиму «движение»."""
        saved = cfg.get("modes") if isinstance(cfg.get("modes"), dict) else None
        out = {}
        for m in self.MODES:
            d = dict(self.DEFAULTS)
            src = saved.get(m) if saved is not None else (cfg if m == "motion" else None)
            if isinstance(src, dict):
                try:
                    d["speed"] = min(10, max(1, int(src.get("speed", d["speed"]))))
                except (TypeError, ValueError):
                    pass
                for k in ("inv_x", "inv_y", "inv_wheel"):
                    d[k] = bool(src.get(k, d[k]))
            out[m] = d
        return out

    def store_mode_cfg(self):
        self.mode_cfg[self.mode] = {"speed": self.speed, "inv_x": self.inv_x,
                                    "inv_y": self.inv_y, "inv_wheel": self.inv_wheel}

    def apply_mode_cfg(self):
        d = self.mode_cfg[self.mode]
        self.speed, self.inv_x, self.inv_y, self.inv_wheel = d["speed"], d["inv_x"], d["inv_y"], d["inv_wheel"]

    def save(self):
        self.store_mode_cfg()
        self.app.save_mouse({"mode": self.mode, "modes": self.mode_cfg,
                             "panel_open": self.panel_open, "cam_opts": self.cam_opts})

    def change_mode(self):
        was_alive = self.alive
        if was_alive:
            self.stop()
        self.store_mode_cfg()
        self.mode = self.MODES[(self.MODES.index(self.mode) + 1) % len(self.MODES)]
        self.apply_mode_cfg()
        self.refresh_settings()
        self.save()
        if was_alive:
            self.start()

    def set_status(self, text, color=MUTED):
        self.status.text = text
        self.status.color = color

    # ----- жизненный цикл -----
    def on_enter(self, *_):
        self.start()

    def on_leave(self, *_):
        self.stop()

    def camera_allowed(self):
        """Спрашивает у Android разрешение на камеру. True, если оно уже есть."""
        try:
            from android.permissions import Permission, check_permission, request_permissions
        except Exception:
            return True  # модуля нет: пусть Java сам сообщит, если доступа не будет
        if check_permission(Permission.CAMERA):
            return True
        request_permissions([Permission.CAMERA], self._camera_perm_result)
        return False

    def _camera_perm_result(self, permissions, grants):
        ok = bool(grants) and all(grants)
        Clock.schedule_once(lambda dt: self._camera_perm_done(ok))

    def _camera_perm_done(self, ok):
        if self.mode != "camera" or not self.alive:
            return
        if ok:
            self.stop()
            self.start()
        else:
            self.set_status(self.CAMERA_ERRORS["no_permission"], BAD)

    def start(self):
        if self.alive:
            return
        self.set_status("")
        self.motion = None
        self.tilt = False
        self.hint = ""
        if self.mode == "finger":
            self.hint = "Води пальцем по области, как по тачпаду"
            self.set_status(self.hint, MUTED)
        elif platform == "android":
            if self.mode == "camera" and not self.camera_allowed():
                self.set_status("Разреши приложению доступ к камере: картинка с неё нигде не показывается", MUTED)
            else:
                self.start_sensor()
        else:
            self.set_status("Датчики движения и камера работают только на телефоне", BAD)
        self.pad.text = self.idle_text()
        self.refresh_settings()
        self.alive = True
        self.gen += 1
        with self.lock:
            self.pending = [0.0, 0.0]
        threading.Thread(target=self._sender, args=(self.gen,), daemon=True).start()
        self.tick_event = Clock.schedule_interval(self._tick, 1 / 50)

    def start_sensor(self):
        """Запускает Java-класс режима: Flow (камера) или Motion (гироскоп, наклон, по столу)."""
        try:
            name = "Flow" if self.mode == "camera" else "Motion"
            motion = autoclass(f"org.vlauncher.phone.{name}")()
            if self.mode == "table":
                motion.setTable(True)
            if self.mode == "camera":
                o = self.cam_opts
                motion.setOptions(bool(o["legacy"]), bool(o["high_fps"]), bool(o["manual_exp"]),
                                  bool(o["fixed_focus"]), bool(o["stab_off"]))
            activity = autoclass("org.kivy.android.PythonActivity").mActivity
            if not motion.start(activity):
                if self.mode == "camera":
                    err = str(motion.getError())
                    self.set_status(self.CAMERA_ERRORS.get(err, f"Камера не запустилась ({err})"), BAD)
                else:
                    self.set_status("Датчики движения недоступны: работают только кнопки и режим «палец»", BAD)
                return
            self.motion = motion
            self.tilt = bool(motion.isTilt())
            if self.mode == "camera":
                self.hint = ("Камера смотрит на поверхность и нигде не показывается. Держи палец на области "
                             "и води телефоном; нужен свет и рисунок на поверхности")
            elif self.mode == "table":
                self.hint = ("Положи телефон на стол, держи руку на области и води им быстрыми "
                             "короткими движениями, как мышью")
            elif self.tilt:
                self.hint = ("Гироскопа нет: курсор едет, пока телефон наклонён, "
                             "и чем сильнее наклон, тем он быстрее")
            if self.hint:
                self.set_status(self.hint, MUTED)
        except Exception as e:
            self.set_status(f"Датчики не запустились: {e}", BAD)

    def stop(self):
        if not self.alive:
            return
        self.alive = False
        self.pad_active = False
        if self.tick_event is not None:
            self.tick_event.cancel()
            self.tick_event = None
        if self.motion is not None:
            try:
                self.motion.stop()
            except Exception:
                pass
            self.motion = None
        held, self.held = list(self.held), set()
        pc = self.app.pc
        if held and pc:  # отпускаем зажатые кнопки, чтобы они не «залипли» на ПК

            def release():
                for name in held:
                    try:
                        pc.mouse_button(name, False)
                    except vlclient.ClientError:
                        pass

            threading.Thread(target=release, daemon=True).start()

    # ----- ввод -----
    def button_event(self, name, down):
        if not self.alive:
            return
        if down:
            self.held.add(name)
        else:
            self.held.discard(name)
        self.events.put(("btn", name, down))

    def wheel_event(self, n):
        """n щелчков от полосы: палец вверх = плюс. Как на телефоне, палец вверх прокручивает страницу вниз."""
        if self.alive and n:
            self.events.put(("wheel", n if self.inv_wheel else -n))

    def idle_text(self):
        if self.mode == "finger":
            return "Води пальцем здесь, как по тачпаду"
        if self.mode == "table":
            return "Зажми здесь и води телефоном по столу"
        if self.mode == "camera":
            return "Зажми здесь и води телефоном над поверхностью"
        return "Зажми здесь и наклоняй телефон" if self.tilt else "Зажми здесь и води телефоном"

    def active_text(self):
        if self.mode == "finger":
            return "Води пальцем"
        if self.mode == "table":
            return "Води телефоном по столу"
        if self.mode == "camera":
            return "Води телефоном"
        return "Наклоняй телефон" if self.tilt else "Двигай телефоном"

    def pad_down(self):
        with self.lock:
            self.pending = [0.0, 0.0]
        if self.motion is not None:
            try:
                self.motion.recenter()  # без гироскопа и по столу: текущее положение становится нулём
                self.motion.take()  # выбрасываем накопленное, пока палец не лежал
            except Exception:
                pass
        self.cam_speed = 0.0
        self.cam_buf = [0.0, 0.0]
        self.pad_active = True
        self.pad.text = self.active_text()

    def pad_up(self):
        self.pad_active = False
        self.cam_buf = [0.0, 0.0]
        self.pad.text = self.idle_text()
        with self.lock:
            self.pending = [0.0, 0.0]
        if self.motion is not None and self.mode == "camera":
            try:
                self.motion.release()  # камера: пока палец не на области, кадры не считаем
            except Exception:
                pass
            if self.hint:
                self.set_status(self.hint, MUTED)

    def camera_status(self):
        """Несколько раз в секунду обновляет подсказку: хорошо ли камера видит поверхность."""
        try:
            err = str(self.motion.getError())
            state = int(self.motion.getState())
        except Exception:
            return
        color = MUTED
        if err:
            text, color = self.CAMERA_ERRORS.get(err, f"Камера: ошибка {err}"), BAD
        elif not self.pad_active:
            return
        elif state == 1:
            text = "Слежу за поверхностью"
            try:
                info = str(self.motion.getInfo())
            except Exception:
                info = ""
            if info:
                text += f" ({info})"
        elif state == 2:
            text = "Мало деталей или слишком быстро"
        else:
            text = "Жду кадры с камеры…"
        if self.status.text != text:
            self.set_status(text, color)

    def pad_move(self, dx, dy):
        """Режим «палец»: сдвиг пальца по области двигает курсор."""
        if self.mode != "finger" or not self.pad_active:
            return
        gain = self.speed / 3.0
        x = dx * gain * (-1 if self.inv_x else 1)
        y = -dy * gain * (-1 if self.inv_y else 1)  # у Kivy ось y вверх, у курсора вниз
        with self.lock:
            self.pending[0] = max(-2000.0, min(2000.0, self.pending[0] + x))
            self.pending[1] = max(-2000.0, min(2000.0, self.pending[1] + y))

    def camera_boost(self, rx, ry, dt):
        """Баллистика курсора в режиме «камера»: медленно ведёшь = точно, быстро ведёшь = дальше."""
        if dt <= 0:
            return 1.0
        k = 1.0 - math.exp(-dt / 0.12)  # скорость сглаживаем: за один тик кадр может не прийти
        self.cam_speed += (math.hypot(rx, ry) / dt - self.cam_speed) * k
        t = (self.cam_speed - self.CAMERA_V_LO) / (self.CAMERA_V_HI - self.CAMERA_V_LO)
        return 1.0 + self.CAMERA_ACCEL * max(0.0, min(1.0, t))

    def _tick(self, dt):
        if self.motion is None:
            return
        try:
            r = self.motion.take()
            rx, ry = float(r[0]), float(r[1])
        except Exception:
            return
        if self.mode == "camera":
            self.tick_n = (self.tick_n + 1) % 12
            if self.tick_n == 0:
                self.camera_status()
        if not self.pad_active:
            return
        gain = {"table": self.TABLE_GAIN, "camera": self.CAMERA_GAIN}.get(self.mode, self.GAIN) * self.speed
        if self.mode == "camera":
            gain *= self.camera_boost(rx, ry, dt)
        x = rx * gain * (-1 if self.inv_x else 1)
        y = ry * gain * (-1 if self.inv_y else 1)
        if self.mode == "camera" and self.cam_opts["smooth"] and self.CAMERA_SMOOTH > 0:
            # кадры приходят пачками (30-60 в секунду), тики чаще: растягиваем каждый шаг на несколько тиков, сумма не меняется
            self.cam_buf[0] += x
            self.cam_buf[1] += y
            k = 1.0 - math.exp(-min(dt, 0.1) / self.CAMERA_SMOOTH)
            x, y = self.cam_buf[0] * k, self.cam_buf[1] * k
            self.cam_buf[0] -= x
            self.cam_buf[1] -= y
        with self.lock:
            self.pending[0] = max(-2000.0, min(2000.0, self.pending[0] + x))
            self.pending[1] = max(-2000.0, min(2000.0, self.pending[1] + y))

    def _report(self, text, color=BAD):
        if text != self.last_msg:
            self.last_msg = text
            Clock.schedule_once(lambda dt: self.set_status(text, color))

    def _sender(self, gen):
        """Отдельный поток: отправляет на ПК нажатия кнопок и накопленное движение курсора."""
        while self.alive and self.gen == gen:
            pc = self.app.pc
            if pc is None:
                time.sleep(0.2)
                continue
            try:
                try:
                    ev = self.events.get(timeout=0.015)
                except queue.Empty:
                    ev = None
                wheel = 0
                while ev is not None:
                    if ev[0] == "wheel":
                        wheel += ev[1]  # несколько щелчков подряд шлём одним запросом
                    else:
                        pc.mouse_button(ev[1], ev[2])
                    try:
                        ev = self.events.get_nowait()
                    except queue.Empty:
                        ev = None
                if wheel:
                    pc.wheel(wheel)
                with self.lock:
                    ix, iy = int(self.pending[0]), int(self.pending[1])
                    self.pending[0] -= ix
                    self.pending[1] -= iy
                if ix or iy:
                    pc.mouse(ix, iy)
                if self.last_msg:
                    self.last_msg = ""
                    Clock.schedule_once(lambda dt: self.set_status(""))
            except vlclient.ClientError as e:
                with self.lock:
                    self.pending = [0.0, 0.0]
                if e.code == 404:
                    self._report("Лаунчер на ПК не умеет управлять мышью: обнови его")
                    time.sleep(2)
                elif e.code == 401:
                    Clock.schedule_once(lambda dt: self.app.dropped("ПК забыл этот телефон: подключи его заново"))
                    return
                else:
                    self._report(str(e))
                    time.sleep(0.5)


class VoicePhoneApp(App):
    title = "Voice Launcher"

    def build(self):
        Window.clearcolor = BG
        self.store = os.path.join(self.user_data_dir, "pc.json")
        self.rec_path = os.path.join(self.user_data_dir, "rec.pcm")
        self.mouse_store = os.path.join(self.user_data_dir, "mouse.json")
        self.pc = self.load_pc()
        self.scanning = False
        self.sm = ScreenManager(transition=NoTransition())
        self.pair_screen = PairScreen(self, name="pair")
        self.main_screen = MainScreen(self, name="main")
        self.mouse_screen = MouseScreen(self, name="mouse")
        self.sm.add_widget(self.pair_screen)
        self.sm.add_widget(self.main_screen)
        self.sm.add_widget(self.mouse_screen)
        self.sm.current = "main" if self.pc else "pair"
        return self.sm

    def on_start(self):
        if platform == "android":
            try:
                from android.permissions import Permission, request_permissions
                request_permissions([Permission.RECORD_AUDIO])
            except Exception:
                pass
        if self.pc:
            self.main_screen.start(self.pc)

    def on_pause(self):
        if self.sm.current == "mouse":
            self.mouse_screen.stop()  # не держим гироскоп включённым в фоне
        return True  # иначе Android закрывает приложение, пока открыт сканер QR

    def on_resume(self):
        if self.sm.current == "mouse":
            self.mouse_screen.start()
        if self.pc and self.sm.current == "main" and not self.main_screen.connected:
            self.main_screen.reload()

    # ----- сохранённый ПК -----
    def load_pc(self):
        try:
            with open(self.store, encoding="utf-8") as f:
                state = json.load(f)
            if state.get("token") and state.get("hosts"):
                return vlclient.Pc(state)
        except (OSError, ValueError):
            pass
        return None

    def save_pc(self):
        if not self.pc:
            return
        try:
            with open(self.store, "w", encoding="utf-8") as f:
                json.dump(self.pc.state, f, ensure_ascii=False)
        except OSError:
            pass

    def open_tab(self, name):
        if self.pc:
            self.sm.current = name

    def load_mouse(self):
        try:
            with open(self.mouse_store, encoding="utf-8") as f:
                data = json.load(f)
            return data if isinstance(data, dict) else {}
        except (OSError, ValueError):
            return {}

    def save_mouse(self, cfg):
        try:
            with open(self.mouse_store, "w", encoding="utf-8") as f:
                json.dump(cfg, f)
        except OSError:
            pass

    def device_name(self):
        if platform == "android":
            try:
                return str(autoclass("android.os.Build").MODEL)
            except Exception:
                pass
        return "Телефон"

    # ----- подключение -----
    def scan_qr(self):
        if platform != "android":
            self.pair_screen.show("Сканер QR работает только на телефоне", BAD)
            return
        if self.scanning:
            return
        try:
            activity = autoclass("org.kivy.android.PythonActivity").mActivity
            autoclass("org.vlauncher.phone.Scanner").start(activity)
        except Exception as e:
            self.pair_screen.show(f"Сканер не запустился: {e}. Введи адрес и код вручную.", BAD)
            return
        self.scanning = True
        self.pair_screen.show("Наведи камеру на QR-код на экране ПК…")
        Clock.schedule_interval(self._poll_scan, 0.3)

    def _poll_scan(self, _dt):
        scanner = autoclass("org.vlauncher.phone.Scanner")
        if not scanner.isDone():
            return True
        self.scanning = False
        text, err = scanner.getResult(), scanner.getError()
        if text:
            info = vlclient.parse_qr(str(text))
            if info:
                self.pair(info["hosts"], info["port"], info["code"])
            else:
                self.pair_screen.show("Это не QR-код лаунчера", BAD)
        elif err and err != "cancel":
            self.pair_screen.show(f"Сканер недоступен ({err}). Введи адрес и код вручную.", BAD)
        else:
            self.pair_screen.show("")
        return False

    def pair(self, hosts, port, code):
        self.pair_screen.show("Подключаюсь…")

        def work():
            try:
                state = vlclient.pair(hosts, port, code, self.device_name())
            except vlclient.ClientError as e:
                Clock.schedule_once(lambda dt: self.pair_screen.show(str(e), BAD))
                return
            Clock.schedule_once(lambda dt: self._paired(state))

        threading.Thread(target=work, daemon=True).start()

    def _paired(self, state):
        self.pc = vlclient.Pc(state)
        self.save_pc()
        self.pair_screen.show("")
        self.sm.current = "main"
        self.main_screen.start(self.pc)

    # ----- отключение -----
    def forget(self):
        pc, self.pc = self.pc, None
        if pc:
            threading.Thread(target=pc.unpair, daemon=True).start()
        try:
            os.remove(self.store)
        except OSError:
            pass
        self.main_screen.pc = None
        self.pair_screen.show("Отключено")
        self.sm.current = "pair"

    def dropped(self, text):
        """ПК сам забыл этот телефон (например, нажали «Забыть все телефоны»)."""
        self.pc = None
        try:
            os.remove(self.store)
        except OSError:
            pass
        self.main_screen.pc = None
        self.pair_screen.show(text, BAD)
        self.sm.current = "pair"


if __name__ == "__main__":
    VoicePhoneApp().run()
