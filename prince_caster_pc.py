"""Prince Caster PC : partage d'ecran vers 5 navigateurs, sur le reseau local."""
import io
import secrets
import socket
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

    def refresh():
        urls = "\n".join(f"http://{ip}:{port}" for ip in local_ips()) or "Aucun reseau : activez le Wi-Fi"
        info.config(text=f"Dans le navigateur, ouvrir :\n{urls}\n\n"
                         f"Spectateurs : {state.viewers} / {MAX_VIEWERS}\n{state.error}")
        win.after(1000, refresh)

    refresh()
    win.mainloop()


if __name__ == "__main__":
    main()
