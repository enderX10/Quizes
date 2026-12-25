"""Quizes for Windows: a window that runs the game on this computer, makes a Wi-Fi network
for guests and controls the game on a Linux device. Build Quizes.exe from it with build_exe.bat."""
import ctypes
import json
import os
import queue
import re
import secrets
import socket
import subprocess
import sys
import threading
import time
import urllib.request
import webbrowser

FROZEN = getattr(sys, 'frozen', False)
PROGRAM = getattr(sys, '_MEIPASS', os.path.dirname(os.path.abspath(__file__)))
NO_WINDOW = 0x08000000
PORTS = range(5000, 5005)
kernel32 = ctypes.WinDLL('kernel32', use_last_error=True) if os.name == 'nt' else None
if kernel32:
    kernel32.CreateEventW.restype = kernel32.OpenProcess.restype = ctypes.c_void_p
    kernel32.SetEvent.argtypes = kernel32.CloseHandle.argtypes = [ctypes.c_void_p]


def data_folder():
    """Next to the program, so quizzes are easy to find; elsewhere if that folder is read-only."""
    folder = os.path.dirname(sys.executable if FROZEN else os.path.abspath(__file__))
    probe = os.path.join(folder, f'.quizes-{os.getpid()}')
    try:
        with open(probe, 'w'):
            pass
        os.remove(probe)
        return folder
    except OSError:
        folder = os.path.join(os.environ['LOCALAPPDATA'], 'Quizes')
        os.makedirs(folder, exist_ok=True)
        return folder


# ---------- The game server, a second copy of this program ----------

def run_server(parent, event_name):
    """Runs until the window asks it to stop or disappears."""
    log = open(os.path.join(os.environ['QUIZES_DATA'], 'data', 'server.log'), 'w', encoding='utf-8', buffering=1)
    sys.stdout = sys.stderr = log
    handles = (ctypes.c_void_p * 2)(kernel32.OpenProcess(0x00100000, False, parent),
                                    kernel32.CreateEventW(None, True, False, event_name))

    def watch():
        kernel32.WaitForMultipleObjects(2, handles, False, 0xFFFFFFFF)
        os._exit(0)
    threading.Thread(target=watch, daemon=True).start()     # a real thread: eventlet isn't loaded yet
    import app
    app.main()


def ping(address, timeout=1.5):
    try:
        with urllib.request.urlopen(f'http://{address}/ping', timeout=timeout) as r:
            return json.load(r).get('app') == 'quizes'
    except (OSError, ValueError, AttributeError):
        return False


def port_is_free(port):
    with socket.socket() as s:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        try:
            s.bind(('0.0.0.0', port))
            return True
        except OSError:
            return False


def lan_address():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        try:
            s.connect(('10.255.255.255', 1))
            return s.getsockname()[0]
        except OSError:
            return ''


class Server:
    def __init__(self, folder):
        self.folder, self.process, self.port, self.key, self.event = folder, None, None, '', None

    def running(self):
        return self.process is not None and self.process.poll() is None

    def start(self):
        if any(ping(f'127.0.0.1:{p}') for p in PORTS if not port_is_free(p)):
            raise RuntimeError('The game already runs on this computer, started some other way (for example with Quizes.bat). Stop it first.')
        self.port = next((p for p in PORTS if port_is_free(p)), None)
        if not self.port:
            raise RuntimeError('Other programs use ports 5000-5004.')
        os.makedirs(os.path.join(self.folder, 'data'), exist_ok=True)
        self.key = secrets.token_urlsafe(24)
        name = 'Local\\Quizes-' + secrets.token_hex(8)
        self.event = kernel32.CreateEventW(None, True, False, name)
        command = [sys.executable] + ([] if FROZEN else ['-W', 'ignore', os.path.abspath(__file__)])
        env = {**os.environ, 'QUIZES_DATA': self.folder, 'QUIZES_KEY': self.key, 'PORT': str(self.port),
               'PYINSTALLER_RESET_ENVIRONMENT': '1'}
        self.process = subprocess.Popen(command + ['--server', str(os.getpid()), name], env=env, cwd=self.folder,
                                        creationflags=NO_WINDOW)
        deadline = time.time() + 40
        while time.time() < deadline and self.running():
            if ping(f'127.0.0.1:{self.port}', 1):
                return
            time.sleep(0.3)
        self.stop()
        raise RuntimeError('The game did not start. Details are in data\\server.log.')

    def stop(self):
        if self.event:
            kernel32.SetEvent(self.event)
        if self.process:
            try:
                self.process.wait(8)
            except subprocess.TimeoutExpired:
                self.process.kill()
        if self.event:
            kernel32.CloseHandle(self.event)
        self.process = self.event = None

    def host_url(self):
        return f'http://localhost:{self.port}/open?key={self.key}'


# ---------- Wi-Fi for guests ----------

HOTSPOT_PROBLEMS = {
    'NoNetwork': 'Connect this computer to any network first (Wi-Fi or cable). Windows needs one to create a hotspot.',
    'DisabledByHardwareLimitation': 'This computer’s Wi-Fi adapter can’t create a network.',
    'DisabledByGroupPolicy': 'The administrator of this computer turned the hotspot off.',
    'DisabledBySystemCapability': 'This version of Windows can’t create a hotspot.',
    'WiFiDeviceOff': 'Turn on Wi-Fi on this computer first.',
}


def hotspot(action, name='', password=''):
    env = {**os.environ, 'QUIZES_HOTSPOT': action, 'QUIZES_WIFI_NAME': name, 'QUIZES_WIFI_PASSWORD': password}
    try:
        done = subprocess.run(
            ['powershell', '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', os.path.join(PROGRAM, 'hotspot.ps1')],
            env=env, stdin=subprocess.DEVNULL, capture_output=True, timeout=90, creationflags=NO_WINDOW)
        answer = json.loads(done.stdout.decode('utf-8').strip().splitlines()[-1])
    except (OSError, ValueError, IndexError, subprocess.TimeoutExpired):
        answer = {'state': 'Unavailable', 'clients': 0, 'max': 0, 'address': '', 'error': 'Windows did not answer.'}
    answer['error'] = HOTSPOT_PROBLEMS.get(answer['error'].split(' ')[0], answer['error'])
    return answer


def wifi_problem(name, password):
    if not 1 <= len(name.encode()) <= 32:
        return 'The Wi-Fi name must have 1 to 32 characters.'
    if not re.fullmatch(r'[ -~]{8,63}', password):
        return 'The password needs 8 to 63 characters: letters without accents, digits or symbols.'
    return ''


def write_json(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path + '.tmp', 'w', encoding='utf-8') as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    os.replace(path + '.tmp', path)


# ---------- The window ----------

BLUE, DARK, GREEN, RED, ORANGE, GREY, TEXT, PALE = (
    '#1976d2', '#1565c0', '#43a047', '#e53935', '#ef6c00', '#78909c', '#37474f', '#e3f2fd')


def main_window():
    import tkinter as tk
    from tkinter import messagebox
    from PIL import Image, ImageDraw, ImageTk

    ctypes.windll.shcore.SetProcessDpiAwareness(1)
    ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID('com.enderx.quizes')
    folder = data_folder()
    saved_path = os.path.join(folder, 'data', 'desktop.json')
    hotspot_path = os.path.join(folder, 'data', 'hotspot.json')
    saved = {'wifi_name': 'Quiz', 'wifi_password': ''.join(secrets.choice('abcdefghjkmnpqrstuvwxyz23456789') for _ in range(8)), 'pi': ''}
    try:
        with open(saved_path, encoding='utf-8') as f:
            saved.update({k: v for k, v in json.load(f).items() if k in saved and isinstance(v, str)})
    except (OSError, ValueError):
        pass
    server = Server(folder)

    root = tk.Tk()
    root.title('Quizes')
    root.configure(bg=BLUE)
    root.resizable(False, False)
    scale = root.winfo_fpixels('1i') / 96
    px = lambda n: round(n * scale)
    images = {}

    def rounded(w, h, r, color, behind):
        key = (w, h, r, color, behind)
        if key not in images:
            big = Image.new('RGB', (w * 4, h * 4), behind)
            ImageDraw.Draw(big).rounded_rectangle((0, 0, w * 4 - 1, h * 4 - 1), r * 4, fill=color)
            images[key] = ImageTk.PhotoImage(big.resize((w, h), Image.LANCZOS))
        return images[key]

    class Button(tk.Label):
        def __init__(self, parent, text, color, command, width=150):
            super().__init__(parent, text=text, fg='white', bg=parent['bg'], bd=0, compound='center', cursor='hand2',
                             font=('Segoe UI', 10, 'bold'), takefocus=1)
            self.color, self.command, self.width, self.on = color, command, px(width), True
            self.draw()
            for event in ('<Button-1>', '<Return>', '<space>'):
                self.bind(event, lambda e: self.on and self.command())
            self.bind('<Enter>', lambda e: self.draw(True))
            self.bind('<Leave>', lambda e: self.draw())
            self.bind('<FocusIn>', lambda e: self.draw(True))
            self.bind('<FocusOut>', lambda e: self.draw())

        def draw(self, hover=False):
            color = self.color if self.on else '#b0bec5'
            if hover and self.on:
                color = '#' + ''.join(f'{int(color[i:i + 2], 16) * 85 // 100:02x}' for i in (1, 3, 5))
            self.configure(image=rounded(self.width, px(40), px(20), color, self['bg']))

        def set(self, text=None, color=None, on=None):
            self.on = self.on if on is None else on
            self.color = color or self.color
            self.configure(text=text or self['text'], cursor='hand2' if self.on else 'arrow')
            self.draw()

    def card(title):
        """A white card; returns its content and the label that shows its state."""
        outer = tk.Frame(root, bg='white', padx=px(20), pady=px(14))
        outer.pack(fill='x', padx=px(18), pady=(0, px(12)))
        top = tk.Frame(outer, bg='white')
        top.pack(fill='x')
        tk.Label(top, text=title, bg='white', fg=DARK, font=('Segoe UI', 13, 'bold')).pack(side='left')
        state = tk.Label(top, text='Checking...', bg='white', fg=GREY, font=('Segoe UI', 10, 'bold'))
        state.pack(side='right')
        return outer, state

    def note(parent, text=''):
        label = tk.Label(parent, text=text, bg='white', fg=TEXT, font=('Segoe UI', 10), justify='left', anchor='w', wraplength=px(470))
        label.pack(fill='x', pady=(px(4), px(8)))
        return label

    def row(parent):
        f = tk.Frame(parent, bg='white')
        f.pack(fill='x', pady=(px(4), 0))
        return f

    def field(parent, label, value, width):
        box = tk.Frame(parent, bg='white')
        box.pack(side='left', padx=(0, px(12)))
        tk.Label(box, text=label, bg='white', fg=GREY, font=('Segoe UI', 9)).pack(anchor='w')
        variable = tk.StringVar(value=value)
        entry = tk.Entry(box, textvariable=variable, width=width, font=('Segoe UI', 11), relief='flat', bg=PALE, fg=TEXT,
                         disabledbackground='#eceff1', disabledforeground=TEXT)
        entry.pack(ipady=px(5))
        return variable, entry

    # Slow work runs in threads; only this queue touches the window.
    done = queue.Queue()

    def pump():
        while not done.empty():
            done.get()()
        root.after(100, pump)

    def work(job, then):
        def run():
            try:
                result, problem = job(), None
            except Exception as e:
                result, problem = None, str(e) or type(e).__name__
            done.put(lambda: then(result, problem))
        threading.Thread(target=run, daemon=True).start()

    head = tk.Frame(root, bg=BLUE)
    head.pack(fill='x', padx=px(18), pady=px(14))
    tk.Label(head, text='QUIZES', bg=BLUE, fg='white', font=('Segoe UI', 24, 'bold')).pack(side='left')

    # --- The game on this computer
    game, game_state = card('Game on this computer')
    game_note = note(game)
    r = row(game)
    guests = {'state': 'Off', 'address': '', 'max': 0, 'clients': 0, 'error': ''}
    busy = {'game': False, 'wifi': False}

    def show_game():
        on = server.running()
        game_state.configure(text='STARTING...' if busy['game'] and not on else 'ON' if on and not busy['game'] else 'OFF',
                             fg=GREEN if on else GREY)
        if on and not busy['game']:
            places = [a for a in (lan_address(), guests['address'] if guests['state'] == 'On' else '') if a]
            where = '  or  '.join(f'http://{a}:{server.port}' for a in dict.fromkeys(places))
            game_note.configure(text=f'Players open the Quizes app, scan the QR code or go to:\n{where}' if where
                                else 'This computer has no network. Connect to Wi-Fi or turn on the guest Wi-Fi below.')
        else:
            game_note.configure(text='Everything starts with one click; the host page opens in your browser.\nPlayers must be on the same network as this computer.')
        start_button.set('STOP' if on else 'START', RED if on else GREEN, not busy['game'])
        open_button.set(on=on and not busy['game'])

    def toggle_game():
        starting = not server.running()
        if not starting and not messagebox.askyesno('Quizes', 'Stop the game? All players will be disconnected.', default='no'):
            return
        busy['game'] = True
        show_game()

        def then(_, problem):
            busy['game'] = False
            show_game()
            if problem:
                messagebox.showerror('Quizes', problem)
            elif starting:
                webbrowser.open(server.host_url())
        work(server.start if starting else server.stop, then)

    start_button = Button(r, 'START', GREEN, toggle_game)
    start_button.pack(side='left', padx=(0, px(10)))
    open_button = Button(r, 'OPEN HOST PAGE', BLUE, lambda: webbrowser.open(server.host_url()), 160)
    open_button.pack(side='left', padx=(0, px(10)))

    def allow():
        if not messagebox.askokcancel('Quizes', 'Use this if phones can’t open the game.\n\nWindows Firewall will let phones on your '
                                      'network connect to Quizes. Windows will ask for permission.'):
            return
        program = sys.executable if FROZEN else getattr(sys, '_base_executable', sys.executable)
        rule = f'advfirewall firewall add rule name="Quizes" dir=in action=allow enable=yes profile=any remoteip=localsubnet program="{program}"'
        ctypes.windll.shell32.ShellExecuteW(None, 'runas', 'netsh', rule, None, 0)
    Button(r, 'PHONES CAN’T JOIN?', GREY, allow, 170).pack(side='left')

    # --- Wi-Fi for guests
    wifi, wifi_state = card('Wi-Fi for guests')
    wifi_note = note(wifi)
    r = row(wifi)
    name, name_entry = field(r, 'Name', saved['wifi_name'], 16)
    password, password_entry = field(r, 'Password', saved['wifi_password'], 16)

    def save():
        saved.update(wifi_name=name.get().strip(), wifi_password=password.get().strip(), pi=pi.get().strip())
        try:
            write_json(saved_path, saved)
        except OSError:
            pass

    def show_wifi():
        on = guests['state'] == 'On'
        wifi_state.configure(text='WAIT...' if busy['wifi'] else f"ON, {guests['clients']} of {guests['max']} devices" if on
                             else 'OFF' if guests['state'] == 'Off' else 'NOT AVAILABLE', fg=GREEN if on else GREY)
        limit = f"at most {guests['max']} devices" if guests['max'] else 'only a few devices'
        text = (f'This computer can make its own Wi-Fi network, for {limit} at a time. For more players use a router. '
                'Guests also get this computer’s internet connection.')
        if on:
            text = 'The lobby shows a QR code that connects phones to this Wi-Fi.'
            if guests['max'] and guests['clients'] >= guests['max']:
                text = 'The guest Wi-Fi is full. More players need another network, such as your router’s.'
        if guests['error'] and not on:
            text = guests['error']
        wifi_note.configure(text=text, fg=ORANGE if guests['error'] and not on else TEXT)
        wifi_button.set('TURN OFF' if on else 'TURN ON', RED if on else GREEN, not busy['wifi'])
        for entry in (name_entry, password_entry):
            entry.configure(state='disabled' if on or busy['wifi'] else 'normal')

    def got_wifi(answer, problem=None):
        busy['wifi'] = False
        guests.update(answer or {'error': problem})
        # The game reads this file to show the Wi-Fi's QR code in the lobby.
        try:
            if guests['state'] == 'On' and guests['address'] and mine['wifi']:
                port = server.port or PORTS[0]
                write_json(hotspot_path, {'wifi_name': saved['wifi_name'], 'wifi_password': saved['wifi_password'],
                                          'game_url': f"http://{guests['address']}:{port}"})
            elif os.path.exists(hotspot_path):
                os.remove(hotspot_path)
        except OSError:
            pass
        show_wifi()
        show_game()

    mine = {'wifi': False}      # whether this window turned the hotspot on

    def toggle_wifi():
        turning_on = guests['state'] != 'On'
        if turning_on:
            problem = wifi_problem(name.get().strip(), password.get().strip())
            if problem:
                messagebox.showwarning('Quizes', problem)
                return
            save()
        busy['wifi'] = True
        show_wifi()

        def then(answer, problem):
            mine['wifi'] = bool(turning_on and answer and answer['state'] == 'On')
            got_wifi(answer, problem)
        if turning_on:
            work(lambda: hotspot('on', saved['wifi_name'], saved['wifi_password']), then)
        else:
            work(lambda: hotspot('off'), then)

    box = tk.Frame(r, bg='white')
    box.pack(side='left', anchor='s')
    wifi_button = Button(box, 'TURN ON', GREEN, toggle_wifi, 120)
    wifi_button.pack()

    # --- The Linux device, such as a Raspberry Pi
    pi_card, pi_state = card('Wi-Fi for guests on Linux device')
    r = row(pi_card)
    pi, _ = field(r, 'User and address, e.g. pi@192.168.1.20', saved['pi'], 26)

    def pi_action(action):
        target = pi.get().strip()
        # The address becomes part of a command, so nothing else may be typed there.
        if not re.fullmatch(r'[A-Za-z0-9_][A-Za-z0-9_-]*@[A-Za-z0-9][A-Za-z0-9.-]*', target):
            messagebox.showwarning('Quizes', 'Enter the Linux device’s user and address, for example pi@192.168.1.20')
            return
        save()
        subprocess.Popen(['cmd', '/c', f'echo Linux device: {action}. Type its password if it asks; it stays invisible.& '
                          f'ssh -t -o ConnectTimeout=6 {target} "sudo systemctl {action} quizes quizes-hotspot" || pause'],
                         creationflags=subprocess.CREATE_NEW_CONSOLE)

    for text, color, action in (('START', GREEN, 'start'), ('STOP', RED, 'stop')):
        box = tk.Frame(r, bg='white')
        box.pack(side='left', anchor='s', padx=(0, px(8)))
        Button(box, text, color, lambda a=action: pi_action(a), 100).pack()
    box = tk.Frame(pi_card, bg='white')
    box.pack(fill='x', pady=(px(8), 0))
    pi_link = tk.Label(box, text='', bg='white', fg=DARK, cursor='hand2', font=('Segoe UI', 10, 'underline'))
    pi_link.pack(side='left')
    pi_link.bind('<Button-1>', lambda e: pi_link['text'] and webbrowser.open(pi_link['text']))

    # --- Keeping the window up to date
    def watch_pi():
        address = pi.get().strip().rpartition('@')[2]
        if not re.fullmatch(r'[A-Za-z0-9.-]+', address):
            pi_state.configure(text='NOT SET', fg=GREY)
            pi_link.configure(text='')
            root.after(3000, watch_pi)
            return

        def then(on, _):
            pi_state.configure(text='ON' if on else 'OFF', fg=GREEN if on else GREY)
            pi_link.configure(text=f'http://{address}:5000/setup' if on else '')
            root.after(5000, watch_pi)
        work(lambda: ping(f'{address}:5000', 3), then)

    def watch_wifi():
        if busy['wifi']:
            root.after(3000, watch_wifi)
            return

        def then(answer, problem):
            if not busy['wifi']:
                got_wifi(answer, problem)
            root.after(15000, watch_wifi)
        work(lambda: hotspot('status'), then)

    was_running = [False]

    def watch_game():
        if not busy['game']:
            if was_running[0] and not server.running():
                messagebox.showerror('Quizes', 'The game stopped unexpectedly. Details are in data\\server.log.')
            was_running[0] = server.running()
            show_game()
        else:
            was_running[0] = False
        root.after(2000, watch_game)

    def close():
        if busy['game'] or busy['wifi']:
            return
        on = [text for text, yes in (('the game', server.running()), ('the guest Wi-Fi', mine['wifi'] and guests['state'] == 'On')) if yes]
        if on and not messagebox.askokcancel('Quizes', f"Closing this window turns off {' and '.join(on)}.", default='cancel'):
            return
        save()
        root.withdraw()
        server.stop()
        if mine['wifi'] and guests['state'] == 'On':
            hotspot('off')
        if os.path.exists(hotspot_path):
            os.remove(hotspot_path)
        root.destroy()

    root.protocol('WM_DELETE_WINDOW', close)
    icon = Image.open(os.path.join(PROGRAM, 'static', 'icon-180.png'))
    images['icon'] = ImageTk.PhotoImage(icon.resize((64, 64), Image.LANCZOS))
    root.iconphoto(True, images['icon'])
    show_game()
    show_wifi()
    pump()
    watch_pi()
    watch_wifi()
    watch_game()
    root.mainloop()


if __name__ == '__main__':
    if len(sys.argv) == 4 and sys.argv[1] == '--server':
        run_server(int(sys.argv[2]), sys.argv[3])
    else:
        main_window()
