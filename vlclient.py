"""Связь телефона с лаунчером на ПК. Только стандартная библиотека Python."""
import json
import threading
import urllib.error
import urllib.request
from urllib.parse import parse_qs, urlparse

DEFAULT_PORT = 38920


class ClientError(Exception):
    def __init__(self, message, code=None):
        super().__init__(message)
        self.code = code  # HTTP-код, если ответил сервер; None — до ПК не достучались


def parse_qr(text):
    """Разбирает строку из QR-кода vlauncher://pair?n=ИМЯ&h=ip1,ip2&p=порт&c=код. Не наш QR — None."""
    try:
        u = urlparse((text or "").strip())
        if u.scheme != "vlauncher" or u.netloc != "pair":
            return None
        q = parse_qs(u.query)
        hosts = [h.strip() for h in q.get("h", [""])[0].split(",") if h.strip()]
        code = q.get("c", [""])[0]
        if not hosts or not code:
            return None
        return {"name": q.get("n", ["ПК"])[0] or "ПК", "hosts": hosts,
                "port": int(q.get("p", [DEFAULT_PORT])[0]), "code": code}
    except (ValueError, IndexError):
        return None


def parse_address(text):
    """'192.168.1.5' или '192.168.1.5:38920' -> (хост, порт) либо None."""
    text = (text or "").strip().replace("http://", "").strip("/")
    if not text:
        return None
    host, _, port = text.partition(":")
    try:
        return host, int(port) if port else DEFAULT_PORT
    except ValueError:
        return None


def request(host, port, path, token=None, data=None, raw=None, headers=None, timeout=6):
    """Один запрос к ПК. Возвращает словарь ответа или бросает ClientError с понятным текстом."""
    h = dict(headers or {})
    body, method = None, "GET"
    if token:
        h["Authorization"] = "Bearer " + token
    if raw is not None:
        body, method = raw, "POST"
        h["Content-Type"] = "application/octet-stream"
    elif data is not None:
        body, method = json.dumps(data).encode("utf-8"), "POST"
        h["Content-Type"] = "application/json"
    req = urllib.request.Request(f"http://{host}:{port}{path}", data=body, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        try:
            msg = json.loads(e.read().decode("utf-8")).get("error") or f"Ошибка {e.code}"
        except Exception:
            msg = f"Ошибка {e.code}"
        raise ClientError(msg, e.code)
    except (urllib.error.URLError, OSError, ValueError) as e:
        raise ClientError("ПК не отвечает: проверь, что лаунчер запущен и телефон в той же сети", None) from e


def find_host(hosts, port, timeout=1.5):
    """Первый по порядку адрес из списка, на котором отвечает лаунчер. Все адреса проверяются одновременно."""
    ok = {}

    def probe(h):
        try:
            if request(h, port, "/api/ping", timeout=timeout).get("app") == "VoiceLauncher":
                ok[h] = True
        except ClientError:
            pass

    threads = [threading.Thread(target=probe, args=(h,), daemon=True) for h in hosts]
    for t in threads:
        t.start()
    for t in threads:
        t.join(timeout + 0.5)
    return next((h for h in hosts if ok.get(h)), None)


def pair(hosts, port, code, device_name):
    """Подключение по коду. Возвращает данные для сохранения на телефоне."""
    host = find_host(hosts, port)
    if not host:
        raise ClientError("ПК не найден: проверь, что лаунчер запущен, а телефон в той же сети Wi-Fi")
    res = request(host, port, "/api/pair", data={"code": code, "device": device_name})
    return {"name": res.get("name") or "ПК", "hosts": list(hosts), "port": port,
            "token": res["token"], "last": host}


class Pc:
    """Подключённый ПК. state — словарь, который телефон хранит на диске."""

    def __init__(self, state):
        self.state = state
        self.host = None

    def connect(self):
        order = ([self.state["last"]] if self.state.get("last") else []) + \
                [h for h in self.state["hosts"] if h != self.state.get("last")]
        host = find_host(order, self.state["port"])
        if not host:
            raise ClientError("ПК недоступен: проверь, что лаунчер запущен, а телефон в той же сети")
        self.host = host
        self.state["last"] = host
        return host

    def _call(self, path, **kw):
        if not self.host:
            self.connect()
        try:
            return request(self.host, self.state["port"], path, token=self.state["token"], **kw)
        except ClientError as e:
            if e.code is None:  # адрес мог поменяться: ищем заново и пробуем ещё раз
                self.host = None
                self.connect()
                return request(self.host, self.state["port"], path, token=self.state["token"], **kw)
            raise

    def commands(self):
        return self._call("/api/commands")

    def run(self, cmd_id, phrase):
        return self._call("/api/run", data={"id": cmd_id, "phrase": phrase}, timeout=35)

    def voice(self, pcm, rate=16000):
        return self._call("/api/voice", raw=pcm, headers={"X-Rate": str(rate)}, timeout=60)

    def mouse(self, dx, dy):
        """Сдвинуть курсор на ПК на dx, dy пикселей."""
        return self._call("/api/mouse", data={"dx": int(dx), "dy": int(dy)}, timeout=3)

    def mouse_button(self, button, down):
        """Нажать (down=True) или отпустить кнопку мыши: 'left' или 'right'."""
        return self._call("/api/mouse", data={"button": button, "state": "down" if down else "up"}, timeout=3)

    def wheel(self, clicks):
        """Покрутить колёсико: положительное число - вверх, отрицательное - вниз (щелчки)."""
        return self._call("/api/mouse", data={"wheel": int(clicks)}, timeout=3)

    def unpair(self):
        try:
            self._call("/api/unpair", data={})
        except ClientError:
            pass
