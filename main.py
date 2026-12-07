"""Голосовой лаунчер: приложение для телефона. Подключается к лаунчеру на ПК по QR-коду,
удерживаешь кнопку и говоришь: звук уходит на ПК, там распознаётся и выполняется команда."""
import json
import os
import threading
import time

from kivy.app import App
from kivy.clock import Clock
from kivy.core.window import Window
from kivy.graphics import Color, Ellipse
from kivy.metrics import dp, sp
from kivy.uix.behaviors import ButtonBehavior
from kivy.uix.boxlayout import BoxLayout
from kivy.uix.button import Button
from kivy.uix.gridlayout import GridLayout
from kivy.uix.label import Label
from kivy.uix.screenmanager import Screen, ScreenManager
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


class VoicePhoneApp(App):
    title = "Voice Launcher"

    def build(self):
        Window.clearcolor = BG
        self.store = os.path.join(self.user_data_dir, "pc.json")
        self.rec_path = os.path.join(self.user_data_dir, "rec.pcm")
        self.pc = self.load_pc()
        self.scanning = False
        self.sm = ScreenManager()
        self.pair_screen = PairScreen(self, name="pair")
        self.main_screen = MainScreen(self, name="main")
        self.sm.add_widget(self.pair_screen)
        self.sm.add_widget(self.main_screen)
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
        return True  # иначе Android закрывает приложение, пока открыт сканер QR

    def on_resume(self):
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
