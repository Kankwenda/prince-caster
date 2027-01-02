"""Prince Caster PC : partage d'ecran vers 5 navigateurs, sur le reseau local."""
import io
import secrets
import socket
import struct
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

from PIL import Image, ImageDraw, ImageGrab

MAX_VIEWERS = 5
MAX_FAILS = 8
QUALITIES = {  # nom : (largeur maxi, qualite JPEG, images par seconde)
    "Fluide": (960, 50, 15),
    "Equilibree": (1280, 65, 15),
    "HD": (1920, 75, 20),
}

PIN = f"{secrets.randbelow(10000):04d}"

PAGE = """<!doctype html><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Prince Caster</title>
<style>body{margin:0;background:#101426;color:#fff;font-family:sans-serif;text-align:center}
h1{color:#f5c542}input,button{font-size:22px;padding:12px;border-radius:12px;border:0;margin:6px}
button{background:#f5c542;color:#101426}img{width:100vw;height:100vh;object-fit:contain;background:#000}</style>
"""
FORM = PAGE + """<h1>Prince Caster</h1><p>%s</p>
<form action="/voir"><input name="pin" inputmode="numeric" maxlength="4" placeholder="Code PIN">
<button>Regarder</button></form>"""
VIEW = PAGE + """<img src="/flux?pin=%s" alt="Flux indisponible (5 personnes maximum)"
onclick="this.requestFullscreen&&this.requestFullscreen()"
onerror="setTimeout(()=>location.reload(),3000)">"""


class State:
    def __init__(self):
        self.cond = threading.Condition()
        self.frame = b""
        self.number = 0
        self.viewers = 0
        self.sharing = False
        self.quality = "Equilibree"
        self.fails = {}
        self.error = ""


state = State()


def cursor_position():
    if sys.platform != "win32":
        return None
    import ctypes
    from ctypes import wintypes
    point = wintypes.POINT()
    ctypes.windll.user32.GetCursorPos(ctypes.byref(point))
    return point.x, point.y


def encode(image, width, quality, cursor=None):
    image = image.convert("RGB")
    if cursor:
        x, y = cursor
        ImageDraw.Draw(image).ellipse((x - 9, y - 9, x + 9, y + 9), outline=(245, 197, 66), width=4)
    if image.width > width:
        image = image.resize((width, round(image.height * width / image.width)), Image.BILINEAR)
    out = io.BytesIO()
    image.save(out, "JPEG", quality=quality)
    return out.getvalue()


def capture_loop(grab=ImageGrab.grab):
    while True:
        if not (state.sharing and state.viewers):
            time.sleep(0.2)
            continue
        start = time.time()
        width, quality, fps = QUALITIES[state.quality]
        try:
            data = encode(grab(), width, quality, cursor_position())
            state.error = ""
            with state.cond:
                if data != state.frame:
                    state.frame = data
                    state.number += 1
                    state.cond.notify_all()
        except Exception as exc:  # ecran verrouille, etc.
            state.error = f"Capture impossible : {exc}"
            time.sleep(1)
        time.sleep(max(0, 1 / fps - (time.time() - start)))


class Handler(BaseHTTPRequestHandler):
    timeout = 10

    def log_message(self, *args):
        pass

    def page(self, html, code=200):
        body = html.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def allowed(self, pin):
        ip = self.client_address[0]
        with state.cond:
            if state.fails.get(ip, 0) >= MAX_FAILS:
                return False
            if pin == PIN:
                return True
            state.fails[ip] = state.fails.get(ip, 0) + 1
        return False

    def do_GET(self):
        url = urlparse(self.path)
        pin = parse_qs(url.query).get("pin", [""])[0]
        if url.path == "/":
            return self.page(FORM % "")
        if url.path not in ("/voir", "/flux"):
            return self.page("", 404)
        if not self.allowed(pin):
            return self.page(FORM % "Code PIN refuse", 403)
        if url.path == "/voir":
            return self.page(VIEW % PIN)
        self.stream()

    def stream(self):
        with state.cond:
            if not state.sharing or state.viewers >= MAX_VIEWERS:
                full = True
            else:
                full = False
                state.viewers += 1
        if full:
            return self.page("Partage arrete ou complet", 503)
        try:
            self.send_response(200)
            self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=image")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            last = -1
            while state.sharing:
                with state.cond:
                    state.cond.wait_for(lambda: state.number != last, timeout=1)
                    frame, last = state.frame, state.number
                if not frame:
                    continue
                # Un appareil lent saute des images sans ralentir les autres.
                self.wfile.write(b"--image\r\nContent-Type: image/jpeg\r\nContent-Length: "
                                 + str(len(frame)).encode() + b"\r\n\r\n" + frame + b"\r\n")
        except OSError:
            pass
        finally:
            with state.cond:
                state.viewers -= 1


def local_ips():
    ips = set()
    try:
        ips.update(socket.gethostbyname_ex(socket.gethostname())[2])
    except OSError:
        pass
    return sorted(ip for ip in ips if not ip.startswith("127."))


def start_server():
    for port in range(8080, 8091):
        try:
            server = ThreadingHTTPServer(("0.0.0.0", port), Handler)
        except OSError:
            continue
        server.daemon_threads = True
        threading.Thread(target=server.serve_forever, daemon=True).start()
        return server, port
    raise OSError("Aucun port libre entre 8080 et 8090")


# ---------- Reception de l'ecran d'un telephone (meme protocole que l'APK) ----------

PHONE_PORT, BEACON_PORT = 47800, 47801
MAGIC = 0x50435354
BEACON = b"PRINCECASTER|"
CONFIG, KEY, DELTA, AUDIO = 1, 2, 3, 4
TOUCH, BUTTON, TEXT, ERASE, ENTER = 10, 11, 12, 13, 14
SAMPLE_RATE = 32000  # son PCM 16 bits mono, comme dans l'APK


class Sound:
    """Joue le son recu ; garde au plus 0,25 s de retard."""
    LIMIT = SAMPLE_RATE * 2 // 4

    def __init__(self):
        self.buffer = bytearray()
        self.lock = threading.Lock()
        self.stream = None

    def start(self):
        import sounddevice
        self.stream = sounddevice.RawOutputStream(
            samplerate=SAMPLE_RATE, channels=1, dtype="int16", latency="low", callback=self.fill)
        self.stream.start()

    def add(self, data):
        with self.lock:
            self.buffer += data
            extra = len(self.buffer) - self.LIMIT
            if extra > 0:
                del self.buffer[:extra + extra % 2]

    def fill(self, out, frames, time_info, status):
        size = len(out)
        with self.lock:
            chunk = bytes(self.buffer[:size])
            del self.buffer[:size]
        out[:] = chunk + bytes(size - len(chunk))  # silence si rien a jouer

    def close(self):
        if self.stream:
            self.stream.close()


def open_sound():
    sound = Sound()
    try:
        sound.start()
    except Exception:  # pas de sortie audio : l'image continue
        return None
    return sound


def read_exact(stream, size):
    data = stream.read(size)
    if len(data) < size:
        raise ConnectionError("connexion coupee")
    return data


def h264_decoder():
    import av
    codec = av.CodecContext.create("h264", "r")
    codec.thread_type = "SLICE"  # pas d'images mises en attente

    def decode(data):
        return [frame.to_image() for frame in codec.decode(av.Packet(data))]

    return decode


class Receiver:
    def __init__(self, ip, pin, new_decoder=h264_decoder, port=PHONE_PORT,
                 new_sound=open_sound):
        self.ip, self.pin, self.port = ip, pin, port
        self.new_decoder = new_decoder
        self.new_sound = new_sound
        self.sound = None
        self.image = None
        self.message = "Connexion..."
        self.running = True
        self.sock = None
        self.ready = False
        threading.Thread(target=self.run, daemon=True).start()

    def close(self):
        self.running = False
        if self.sock:
            try:
                self.sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            self.sock.close()

    def command(self, kind, payload=b""):
        if not self.ready:
            return
        try:
            self.sock.sendall(struct.pack(">Bi", kind, len(payload)) + payload)
        except OSError:
            self.ready = False

    def touch(self, x1, y1, x2, y2, ms):
        self.command(TOUCH, struct.pack(">ffffi", x1, y1, x2, y2, int(ms)))

    def run(self):
        self.sound = self.new_sound()
        try:
            self.loop()
        finally:
            if self.sound:
                self.sound.close()

    def loop(self):
        while self.running:
            try:
                self.receive()
            except ImportError:
                self.message = "Module video manquant (av)"
                return
            except Exception:
                self.message = "Connexion perdue, nouvel essai..."
            self.ready = False
            if self.running:
                time.sleep(1.5)

    def receive(self):
        with socket.create_connection((self.ip, self.port), timeout=6) as sock:
            self.sock = sock
            pin = self.pin.encode()
            sock.sendall(struct.pack(">iH", MAGIC, len(pin)) + pin)
            stream = sock.makefile("rb")
            if read_exact(stream, 1) != b"\x01":
                self.message = "Code PIN refuse"
                self.running = False
                return
            self.ready = True
            self.message = "En attente de l'image..."
            decode, header = None, b""
            while self.running:
                kind, size = struct.unpack(">Bi", read_exact(stream, 5))
                if not 0 <= size <= 8_000_000:
                    raise ConnectionError("paquet invalide")
                data = read_exact(stream, size)
                if kind == CONFIG:
                    # largeur, hauteur, puis les reglages H.264
                    decode, header = self.new_decoder(), data[8:]
                elif kind in (KEY, DELTA) and decode:
                    for image in decode(header + data):
                        self.image, self.message = image, ""
                    header = b""
                elif kind == AUDIO and self.sound:
                    self.sound.add(data)


def find_phones(found):
    """Ecoute les annonces des telephones qui partagent."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind(("", BEACON_PORT))
    except OSError:
        return
    while True:
        data, address = sock.recvfrom(256)
        if data.startswith(BEACON):
            found[address[0]] = (data[len(BEACON):].decode("utf-8", "replace"), time.time())


def open_receiver(win, phones):
    import tkinter as tk
    from PIL import ImageTk

    bg, gold = "#101426", "#f5c542"
    top = tk.Toplevel(win, bg=bg)
    top.title("Recevoir un telephone")
    top.geometry("520x760")

    bar = tk.Frame(top, bg=bg, padx=10, pady=10)
    bar.pack(fill="x")
    tk.Label(bar, text="Telephone (ou IP)", fg="white", bg=bg).grid(row=0, column=0, sticky="w")
    tk.Label(bar, text="Code PIN", fg="white", bg=bg).grid(row=1, column=0, sticky="w")
    ip = tk.StringVar()
    pin = tk.StringVar()
    tk.Entry(bar, textvariable=ip, width=18).grid(row=0, column=1, padx=6, pady=3)
    tk.Entry(bar, textvariable=pin, width=18).grid(row=1, column=1, padx=6, pady=3)
    found = tk.Frame(top, bg=bg)
    found.pack(fill="x")
    keys = tk.Frame(top, bg=bg)
    keys.pack(fill="x", side="bottom")
    for number, name in enumerate(("Retour", "Accueil", "Applications")):
        tk.Button(keys, text=name, command=lambda n=number: send(BUTTON, bytes([n]))).pack(
            side="left", expand=True, fill="x", padx=4, pady=6)
    screen = tk.Label(top, text="En attente", fg="white", bg="black", compound="center", takefocus=True)
    screen.pack(fill="both", expand=True)
    current = {"receiver": None, "shown": None, "list": None}

    def connect():
        if current["receiver"]:
            current["receiver"].close()
        if ip.get().strip() and len(pin.get().strip()) == 4:
            current["receiver"] = Receiver(ip.get().strip(), pin.get().strip())

    tk.Button(bar, text="Se connecter", bg=gold, fg=bg, command=connect).grid(row=0, column=2, rowspan=2)

    def send(kind, payload=b""):
        if current["receiver"]:
            current["receiver"].command(kind, payload)

    def position(event, inside=True):
        """Position de la souris dans l'image, de 0 a 1."""
        photo = getattr(screen, "photo", None)
        if not photo:
            return None
        x = (event.x - (screen.winfo_width() - photo.width()) / 2) / photo.width()
        y = (event.y - (screen.winfo_height() - photo.height()) / 2) / photo.height()
        if inside and not (0 <= x <= 1 and 0 <= y <= 1):
            return None
        return min(max(x, 0), 1), min(max(y, 0), 1)

    press = {}

    def down(event):
        screen.focus_set()
        press["start"] = (position(event), time.time())

    def up(event):
        start, when = press.pop("start", (None, 0))
        end = position(event, inside=False)
        if not start or not end or not current["receiver"]:
            return
        if abs(end[0] - start[0]) < 0.015 and abs(end[1] - start[1]) < 0.015:
            end = start  # appui simple, ou long si la souris reste enfoncee
        current["receiver"].touch(*start, *end, (time.time() - when) * 1000)

    def wheel(event):
        point = position(event)
        if point and current["receiver"]:
            step = 0.2 if event.delta > 0 else -0.2
            current["receiver"].touch(*point, point[0], min(max(point[1] + step, 0), 1), 200)

    def key(event):
        if event.keysym == "BackSpace":
            send(ERASE)
        elif event.keysym == "Return":
            send(ENTER)
        elif event.keysym == "Escape":
            send(BUTTON, bytes([0]))
        elif event.char and event.char.isprintable():
            send(TEXT, event.char.encode())

    screen.bind("<ButtonPress-1>", down)
    screen.bind("<ButtonRelease-1>", up)
    screen.bind("<Button-3>", lambda e: send(BUTTON, bytes([0])))
    screen.bind("<MouseWheel>", wheel)
    screen.bind("<Key>", key)

    def show():
        if not top.winfo_exists():
            return
        live = tuple((a, n) for a, (n, t) in phones.items() if time.time() - t < 4)
        if live != current["list"]:
            current["list"] = live
            for child in found.winfo_children():
                child.destroy()
            for address, name in live:
                tk.Button(found, text=f"{name}  ({address})",
                          command=lambda a=address: ip.set(a)).pack(pady=2)
        receiver = current["receiver"]
        if receiver:
            key = (receiver.image, screen.winfo_width(), screen.winfo_height())
            old = current["shown"]
            if receiver.image and (not old or old[0] is not key[0] or old[1:] != key[1:]):
                current["shown"] = key
                picture = receiver.image.copy()
                picture.thumbnail((max(key[1] - 4, 50), max(key[2] - 4, 50)))
                screen.photo = ImageTk.PhotoImage(picture)
                screen.config(image=screen.photo)
            screen.config(text=receiver.message)
        top.after(30, show)

    def closed():
        if current["receiver"]:
            current["receiver"].close()
        top.destroy()

    top.protocol("WM_DELETE_WINDOW", closed)
    show()


def main():
    import tkinter as tk

    if sys.platform == "win32":
        import ctypes
        ctypes.windll.user32.SetProcessDPIAware()

    _, port = start_server()
    threading.Thread(target=capture_loop, daemon=True).start()

    bg, gold = "#101426", "#f5c542"
    win = tk.Tk()
    win.title("Prince Caster PC")
    win.configure(bg=bg, padx=30, pady=20)
    tk.Label(win, text="Prince Caster", font=("Segoe UI", 24, "bold"), fg=gold, bg=bg).pack()
    tk.Label(win, text=f"Code PIN : {PIN}", font=("Segoe UI", 20), fg="white", bg=bg).pack(pady=8)
    info = tk.Label(win, font=("Segoe UI", 12), fg="white", bg=bg, justify="center")
    info.pack(pady=8)

    choice = tk.StringVar(value=state.quality)
    for name in QUALITIES:
        tk.Radiobutton(win, text=name, value=name, variable=choice, fg="white", bg=bg,
                       selectcolor=bg, command=lambda: setattr(state, "quality", choice.get())).pack()

    def toggle():
        with state.cond:
            state.sharing = not state.sharing
            state.frame = b""
            state.fails.clear()
        button.config(text="Arreter le partage" if state.sharing else "Demarrer le partage")

    button = tk.Button(win, text="Demarrer le partage", font=("Segoe UI", 14, "bold"),
                       bg=gold, fg=bg, command=toggle, padx=20, pady=8)
    button.pack(pady=12)

    phones = {}
    threading.Thread(target=find_phones, args=(phones,), daemon=True).start()
    tk.Button(win, text="Recevoir un telephone", font=("Segoe UI", 12),
              command=lambda: open_receiver(win, phones), padx=16, pady=6).pack()

    def refresh():
        urls = "\n".join(f"http://{ip}:{port}" for ip in local_ips()) or "Aucun reseau : activez le Wi-Fi"
        info.config(text=f"Dans le navigateur, ouvrir :\n{urls}\n\n"
                         f"Spectateurs : {state.viewers} / {MAX_VIEWERS}\n{state.error}")
        win.after(1000, refresh)

    refresh()
    win.mainloop()


if __name__ == "__main__":
    main()
