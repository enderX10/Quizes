import eventlet
eventlet.monkey_patch()

import base64
import hmac
import io
import json
import os
import random
import secrets
import shutil
import socket
import time
import zipfile

import segno
from flask import (Flask, Response, abort, jsonify, redirect, render_template,
                   request, send_from_directory, session, url_for)
from flask_socketio import SocketIO, disconnect, emit, join_room
from PIL import Image, ImageOps

PROGRAM = os.path.dirname(os.path.abspath(__file__))      # pages and other files that come with the game
BASE = os.environ.get('QUIZES_DATA') or PROGRAM           # quizzes, themes and settings of this host
QUIZ_FOLDER = os.path.join(BASE, 'quizzes')
IMAGE_FOLDER = os.path.join(QUIZ_FOLDER, 'images')
THEME_FOLDER = os.path.join(BASE, 'themes')
DATA_FOLDER = os.path.join(BASE, 'data')
LANGUAGE_FOLDER = os.path.join(BASE, 'languages')
TOOLS = ('generator.html', 'language_generator.html')
for folder in (QUIZ_FOLDER, IMAGE_FOLDER, THEME_FOLDER, DATA_FOLDER):
    os.makedirs(folder, exist_ok=True)
if not os.path.exists(LANGUAGE_FOLDER):
    shutil.copytree(os.path.join(PROGRAM, 'languages'), LANGUAGE_FOLDER)

COUNTDOWN = 3          # seconds before each question (the image downloads during this time)
LATE_GRACE = 1.5       # how long we wait after time is up for answers still on their way
MAX_LAG = 3.0          # the most network delay we accept when scoring
RECONNECT_GRACE = 5.0  # how long we wait for a player who lost connection
MAX_NICK = 20
PORT = int(os.environ.get('PORT', 5000))
DISCOVERY_PORT = 5005  # UDP port on which phones and other servers look for games
IMAGE_SIZE = 1000      # longest side of an image sent to players, in pixels


def load_secret(name, make):
    """Reads a secret from the data/ folder, creating it on first run."""
    path = os.path.join(DATA_FOLDER, name)
    if os.path.exists(path):
        with open(path, encoding='utf-8') as f:
            value = f.read().strip()
        if value:
            return value
    value = make()
    with open(path, 'w', encoding='utf-8') as f:
        f.write(value)
    return value


def load_settings():
    settings = {'wifi_name': '', 'wifi_password': '', 'game_url': ''}
    # The Windows program keeps the second file while its guest Wi-Fi is on.
    for path in (os.path.join(BASE, 'settings.json'), os.path.join(DATA_FOLDER, 'hotspot.json')):
        if os.path.exists(path):
            with open(path, encoding='utf-8') as f:
                settings.update(json.load(f))
    return settings


HOST_PASSWORD = load_secret(
    'host_password.txt',
    lambda: ''.join(secrets.choice('abcdefghjkmnpqrstuvwxyz23456789') for _ in range(8)))

OPEN_KEY = os.environ.get('QUIZES_KEY', '')   # lets the Windows program open the host page without a password

app = Flask(__name__)
app.config['SECRET_KEY'] = load_secret('session_key.txt', lambda: secrets.token_hex(32))
app.config['SESSION_COOKIE_SAMESITE'] = 'Lax'
app.config['MAX_CONTENT_LENGTH'] = 50 * 1024 * 1024
app.config['SEND_FILE_MAX_AGE_DEFAULT'] = 24 * 3600
socketio = SocketIO(app, async_mode='eventlet', ping_interval=10, ping_timeout=10)

PLAYERS = 'players'
HOST = 'host'


def empty_game():
    return {
        'pin': '', 'title': '', 'questions': [], 'index': 0, 'theme': {}, 'warnings': [],
        'phase': 'lobby',   # lobby, countdown, question, reveal, leaderboard, podium
        'round': 0,         # grows with every phase change; stops outdated countdowns
        'started': 0.0, 'options': [], 'qid': '',
        'players': {},      # permanent phone id -> player
    }


game = empty_game()
sid_to_token = {}
SERVER_ID = secrets.token_hex(8)
peers = {}  # other game servers on this network: id -> url, pin, title, seen


# ---------- Quizzes, images and themes ----------

def list_quizzes():
    return sorted(f for f in os.listdir(QUIZ_FOLDER) if f.endswith('.json'))


def list_themes():
    return sorted(f for f in os.listdir(THEME_FOLDER) if os.path.isdir(os.path.join(THEME_FOLDER, f)))


def plain_name(name):
    """Just the file or folder name, without a path, so nothing is saved elsewhere."""
    name = os.path.basename(str(name).replace('\\', '/')).strip()
    name = ''.join(c for c in name if c not in '<>:"|?*' and ord(c) >= 32)
    return '' if name.strip('. ') == '' else name


def as_list(value):
    return value if isinstance(value, list) else [value]


def parse_question(raw):
    """Turns the new format (options) and the old one (a, b, c, d) into a single form."""
    kind = str(raw.get('type', 'single'))
    options = [str(o) for o in raw.get('options') or []]
    letters = {}
    if not options:
        for letter in 'abcdef':
            if raw.get(letter):
                letters[letter] = len(options)
                options.append(str(raw[letter]))
    correct = as_list(raw.get('correct', []))
    if kind == 'sort':
        correct = list(options)
    elif kind == 'text':
        correct = [str(c) for c in correct]
        if not correct:
            raise ValueError('no correct answer')
    else:
        indices = []
        for c in correct:
            letter = str(c).strip().lower()
            if letter in letters:
                indices.append(letters[letter])
            else:
                indices.append(int(c))
        if not indices or any(not 0 <= i < len(options) for i in indices):
            raise ValueError('invalid correct answer')
        correct = indices
    limit = float(raw.get('time', 20))
    image = str(raw.get('image') or '')
    embedded = image.startswith('data:image/')  # the quiz generator stores images in the quiz file
    return {
        'q': str(raw['q']), 'type': kind, 'options': options, 'correct': correct,
        'time': limit if limit > 0 else 20, 'points': int(raw.get('points', 1000)),
        'image_file': 'from the quiz file' if embedded else plain_name(image),
        'image_data': image.partition(',')[2] if embedded else None, 'image': None, 'image_id': None,
    }


def prepare_image(source):
    """Shrinks an image so it downloads quickly to every phone."""
    with Image.open(source) as img:
        img = ImageOps.exif_transpose(img)
        img.thumbnail((IMAGE_SIZE, IMAGE_SIZE))
        img = img.convert('RGBA')
        flat = Image.new('RGB', img.size, 'white')
        flat.paste(img, mask=img.getchannel('A'))
        out = io.BytesIO()
        flat.save(out, 'JPEG', quality=80, optimize=True)
        return out.getvalue()


def load_quiz(filename):
    with open(os.path.join(QUIZ_FOLDER, filename), encoding='utf-8-sig') as f:
        data = json.load(f)
    questions, warnings = [], []
    for number, raw in enumerate(data['questions'], 1):
        try:
            q = parse_question(raw)
        except (KeyError, TypeError, ValueError, AttributeError) as e:
            warnings.append(f'Question {number} skipped: {e}')
            continue
        if q['image_file']:
            try:
                embedded = q.pop('image_data')
                q['image'] = prepare_image(io.BytesIO(base64.b64decode(embedded)) if embedded
                                           else os.path.join(IMAGE_FOLDER, q['image_file']))
                # A random name: it doesn't reveal the answer and can't be guessed before the question.
                q['image_id'] = secrets.token_urlsafe(12)
            except Exception:
                warnings.append(f"Question {number}: could not load image {q['image_file']}")
        questions.append(q)
    if not questions:
        raise ValueError('the quiz has no valid questions')
    return str(data.get('title', filename)), questions, warnings


def load_theme(name):
    path = os.path.join(THEME_FOLDER, name, 'config.json')
    if name not in list_themes() or not os.path.exists(path):
        return {}
    with open(path, encoding='utf-8-sig') as f:
        files = json.load(f).get('files', {})
    version = int(os.path.getmtime(path))

    def link(file):
        return f'/themes/{name}/{file}?v={version}' if file else ''
    return {
        'lobby_bg': link(files.get('lobby')), 'game_bg': link(files.get('game')),
        'music': link(files.get('music')), 'avatars': [link(a) for a in files.get('avatars', [])],
    }


def save_theme_zip(file):
    with zipfile.ZipFile(file.stream) as z:
        try:
            wanted = json.loads(z.read('config.json').decode('utf-8-sig')).get('name', '')
        except (KeyError, ValueError):
            wanted = ''
        name = plain_name(wanted) or plain_name(os.path.splitext(file.filename)[0])
        if not name:
            raise ValueError('the theme has no name')
        target = os.path.join(THEME_FOLDER, name)
        if os.path.exists(target):
            shutil.rmtree(target)
        os.makedirs(target)
        z.extractall(target)


# ---------- Languages ----------

def list_languages():
    return sorted(f[:-5] for f in os.listdir(LANGUAGE_FOLDER) if f.endswith('.json'))


def read_language(source):
    """Keeps only texts, whatever else the file contains."""
    data = json.load(source)
    texts = data.get('texts') if isinstance(data, dict) else None
    if not isinstance(texts, dict):
        raise ValueError('this is not a language file')
    texts = {str(k): v.strip() for k, v in texts.items() if isinstance(v, str) and v.strip()}
    return {'name': str(data.get('name', '')).strip(), 'texts': texts}


def save_language(file):
    data = read_language(io.TextIOWrapper(file.stream, encoding='utf-8-sig'))
    name = plain_name(data['name'] or os.path.splitext(file.filename)[0])
    if not name:
        raise ValueError('the language has no name')
    with open(os.path.join(LANGUAGE_FOLDER, name + '.json'), 'w', encoding='utf-8') as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    return name


def chosen_language():
    """The language's name, or nothing for English."""
    try:
        with open(os.path.join(DATA_FOLDER, 'language.txt'), encoding='utf-8') as f:
            name = f.read().strip()
    except OSError:
        return ''
    return name if name in list_languages() else ''


def choose_language(name):
    if name and name not in list_languages():
        raise ValueError('no such language')
    with open(os.path.join(DATA_FOLDER, 'language.txt'), 'w', encoding='utf-8') as f:
        f.write(name)


def language_id():
    """Changes with every change of the texts, so open pages know when to load them again."""
    name = chosen_language()
    return f"{name}-{os.stat(os.path.join(LANGUAGE_FOLDER, name + '.json')).st_mtime_ns}" if name else ''


@app.route('/language.js')
def language_js():
    name, texts = chosen_language(), {}
    if name:
        try:
            with open(os.path.join(LANGUAGE_FOLDER, name + '.json'), encoding='utf-8-sig') as f:
                texts = read_language(f)['texts']
        except (OSError, ValueError):
            pass    # a damaged file: the game stays in English
    return Response(f"window.LANGUAGE = {json.dumps({'id': language_id(), 'texts': texts})};",
                    mimetype='text/javascript', headers={'Cache-Control': 'no-store'})


# ---------- Pages ----------

def is_host():
    return session.get('host') is True


def lan_address():
    """This device's address on the local network. Sends nothing."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(('10.255.255.255', 1))
        return s.getsockname()[0]
    except OSError:
        return None
    finally:
        s.close()


def game_url():
    settings = load_settings()
    if settings['game_url']:
        return settings['game_url'].rstrip('/')
    name, _, port = request.host.partition(':')
    if name in ('localhost', '127.0.0.1'):
        name = lan_address() or name
    return f'http://{name}:{port}' if port else f'http://{name}'


def qr_svg(text):
    return segno.make(text, micro=False).svg_inline(border=2, omitsize=True, dark='#000', light='#fff')


def wifi_qr():
    settings = load_settings()
    if not settings['wifi_name']:
        return None

    def esc(value):
        return ''.join('\\' + c if c in '\\;,:"' else c for c in value)
    kind = 'WPA' if settings['wifi_password'] else 'nopass'
    return qr_svg(f"WIFI:T:{kind};S:{esc(settings['wifi_name'])};P:{esc(settings['wifi_password'])};;")


@app.route('/')
def index():
    return render_template('index.html')


@app.route('/ping')
def ping():
    """This is how the Android app recognises the game server."""
    bssid = ''
    try:
        with open('/sys/class/net/ap0/address', encoding='ascii') as f:   # the Pi's game Wi-Fi
            bssid = f.read().strip()
    except OSError:
        pass
    return jsonify(app='quizes', version=2, wifi_name=load_settings()['wifi_name'], bssid=bssid)


@app.route('/themes/<path:filename>')
def serve_theme_file(filename):
    return send_from_directory(THEME_FOLDER, filename)


@app.route('/img/<image_id>')
def serve_image(image_id):
    for q in game['questions']:
        if q['image_id'] and q['image_id'] == image_id:
            return Response(q['image'], mimetype='image/jpeg',
                            headers={'Cache-Control': 'private, max-age=3600'})
    abort(404)


@app.route('/login', methods=['GET', 'POST'])
def login():
    error = None
    if request.method == 'POST':
        given = request.form.get('password', '').strip()
        if hmac.compare_digest(given.encode(), HOST_PASSWORD.encode()):
            session['host'] = True
            return redirect(url_for('setup'))
        eventlet.sleep(1)  # makes guessing the password harder
        error = 'Wrong password'
    return render_template('login.html', error=error)


@app.route('/open')
def open_as_host():
    """The Windows program opens this address with a key that only it knows."""
    if OPEN_KEY and hmac.compare_digest(request.args.get('key', '').encode(), OPEN_KEY.encode()):
        session['host'] = True
    return redirect(url_for('host_lobby' if game_is_open() else 'setup'))


@app.route('/tools/<name>')
def tool(name):
    if name not in TOOLS:
        abort(404)
    return send_from_directory(PROGRAM, name, max_age=0)


@app.route('/setup', methods=['GET', 'POST'])
def setup():
    if not is_host():
        return redirect(url_for('login'))
    message = error = None
    if request.method == 'POST':
        try:
            if 'theme_zip' in request.files:
                save_theme_zip(request.files['theme_zip'])
                message = 'Theme uploaded.'
            elif 'quiz_upload' in request.files:
                file = request.files['quiz_upload']
                name = plain_name(file.filename)
                if not name.endswith('.json'):
                    raise ValueError('the quiz must be a .json file')
                file.save(os.path.join(QUIZ_FOLDER, name))
                message = f'Quiz {name} uploaded.'
            elif 'language_upload' in request.files:
                name = save_language(request.files['language_upload'])
                choose_language(name)
                message = f'Language {name} uploaded and chosen.'
            elif 'quiz_file' in request.form:
                if request.form['quiz_file'] not in list_quizzes():
                    raise ValueError('no such quiz')
                if 'language' in request.form:
                    choose_language(request.form['language'])
                start_lobby(request.form['quiz_file'], request.form.get('theme_folder', ''),
                            request.form.get('pin', '').strip())
                return redirect(url_for('host_lobby'))
        except (ValueError, KeyError, TypeError, AttributeError, OSError, zipfile.BadZipFile) as e:
            error = f'Something went wrong: {e}'
    return render_template('setup.html', quizzes=list_quizzes(), themes=list_themes(),
                           languages=list_languages(), language=chosen_language(),
                           message=message, error=error)


def start_lobby(quiz_file, theme, pin):
    global game
    title, questions, warnings = load_quiz(quiz_file)
    if not pin.isdigit():
        raise ValueError('the PIN must be a number')
    new = empty_game()
    new.update(pin=pin, title=title, questions=questions, warnings=warnings,
               theme=load_theme(theme), round=game['round'] + 1)
    game = new
    sid_to_token.clear()
    socketio.emit('game_closed', room=PLAYERS)
    socketio.close_room(PLAYERS)


@app.route('/host')
def host_lobby():
    if not is_host():
        return redirect(url_for('login'))
    if not game['pin']:
        return redirect(url_for('setup'))
    url = game_url()
    return render_template('host.html', pin=game['pin'], title=game['title'], theme=game['theme'],
                           warnings=game['warnings'], url=url, wifi_name=load_settings()['wifi_name'],
                           url_qr=qr_svg(f"{url}/?pin={game['pin']}"), wifi_qr=wifi_qr())


# ---------- Finding games on the network ----------

def game_is_open():
    return bool(game['pin']) and game['phase'] != 'podium'


def other_games():
    now = time.monotonic()
    return [p for p in peers.values() if p['pin'] and now - p['seen'] < 10]


def answer_discovery():
    """Tells phones and other servers that ask on the network about this server."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        s.bind(('0.0.0.0', DISCOVERY_PORT))
    except OSError as e:
        print(f'  Automatic game search is off: {e}', flush=True)
        return
    while True:
        try:
            data, sender = s.recvfrom(512)
            if json.loads(data) != {'app': 'quizes', 'ask': 'games'}:
                continue
            s.sendto(json.dumps({
                'app': 'quizes', 'id': SERVER_ID, 'port': PORT, 'title': game['title'][:80],
                'pin': game['pin'] if game_is_open() else '',
            }).encode(), sender)
        except (OSError, ValueError):
            socketio.sleep(0.05)


def look_for_others():
    """Keeps the list of other game servers up to date."""
    while True:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            s.settimeout(1)
            targets = {'255.255.255.255'}
            address = lan_address()
            if address:
                targets.add(address.rsplit('.', 1)[0] + '.255')
            for target in targets:
                try:
                    s.sendto(b'{"app": "quizes", "ask": "games"}', (target, DISCOVERY_PORT))
                except OSError:
                    pass
            while True:
                data, sender = s.recvfrom(1024)
                try:
                    found = json.loads(data)
                    pin = str(found['pin'])
                    if found['app'] != 'quizes' or found['id'] == SERVER_ID or (pin and not pin.isdigit()):
                        continue
                    peers[str(found['id'])] = {
                        'url': f"http://{sender[0]}:{int(found['port'])}", 'pin': pin, 'seen': time.monotonic()}
                except (ValueError, KeyError, TypeError):
                    pass
        except OSError:
            pass  # nobody else has answered
        finally:
            s.close()
        for key in [k for k, p in peers.items() if time.monotonic() - p['seen'] > 60]:
            del peers[key]
        socketio.sleep(2)


@app.route('/games')
def games():
    """With a single game on the network, players don't need a PIN."""
    others = other_games()
    here = game_is_open()
    answer = jsonify(here=here, title=game['title'] if here else '', count=len(others) + here,
                     language=language_id(),
                     other=others[0]['url'] if len(others) == 1 and not here else None)
    answer.headers['Cache-Control'] = 'no-store'
    return answer


# ---------- Game flow ----------

def current_question():
    return game['questions'][game['index']]


def image_url(q):
    return f"/img/{q['image_id']}" if q['image_id'] else None


def public_players():
    return [{'name': p['name'], 'score': p['score'], 'avatar': p['avatar'],
             'online': p['sid'] is not None} for p in game['players'].values()]


def send_players():
    socketio.emit('update_player_list', public_players(), room=HOST)


def send_answer_count():
    answered = sum(p['answer'] is not None for p in game['players'].values())
    socketio.emit('answer_count', {'answered': answered, 'total': len(game['players'])}, room=HOST)


def question_data():
    """The question without its correct answers, with the time that is really left."""
    q = current_question()
    return {
        'qid': game['qid'], 'index': game['index'] + 1, 'total': len(game['questions']),
        'q': q['q'], 'time': max(0, q['time'] - (time.monotonic() - game['started'])),
        'full_time': q['time'], 'type': q['type'], 'options': game['options'], 'image': image_url(q),
    }


def set_phase(phase):
    game['phase'] = phase
    game['round'] += 1
    return game['round']


def begin_countdown():
    for p in game['players'].values():
        p['answer'] = None
        p['gained'] = 0
        p['result'] = None
    number = set_phase('countdown')
    # Phones learn the image address only now and download it during the countdown.
    image = image_url(current_question())
    socketio.emit('show_countdown', {'seconds': COUNTDOWN, 'image': image}, room=HOST)
    socketio.emit('player_prepare', {'image': image}, room=PLAYERS)
    socketio.start_background_task(run_question, number)


def run_question(number):
    socketio.sleep(COUNTDOWN)
    if game['round'] != number:
        return
    q = current_question()
    options = list(q['options'])
    if q['type'] == 'sort' and len(set(options)) > 1:
        while options == q['options']:
            random.shuffle(options)
    game['options'] = options
    game['qid'] = secrets.token_hex(4)
    game['started'] = time.monotonic()
    number = set_phase('question')
    socketio.emit('new_question', {'question': question_data()}, room=HOST)
    socketio.emit('new_question', {'question': question_data(), 'answered': False}, room=PLAYERS)
    send_answer_count()
    while game['round'] == number:
        if everyone_answered() or time.monotonic() - game['started'] >= q['time'] + LATE_GRACE:
            reveal()
            return
        socketio.sleep(0.2)


def everyone_answered():
    """A disconnected player gets a moment to return; after that the game doesn't wait."""
    now = time.monotonic()
    answered = False
    for p in game['players'].values():
        if p['answer'] is not None:
            answered = True
        elif p['sid'] is not None or now - p['lost_at'] < RECONNECT_GRACE:
            return False
    return answered


def check_answer(q, answer):
    """Returns (is it correct, how many matched, how many there were to match)."""
    correct = q['correct']
    if q['type'] == 'text':
        ok = isinstance(answer, str) and answer.strip().lower() in [c.strip().lower() for c in correct]
        return ok, 0, 0
    if not isinstance(answer, list):
        answer = [answer]
    if q['type'] == 'sort':
        return answer == correct, sum(a == c for a, c in zip(answer, correct)), len(correct)
    try:
        chosen = {int(a) for a in answer}
    except (TypeError, ValueError):
        return False, 0, len(correct)
    return chosen == set(correct), len(chosen & set(correct)), len(correct)


def reveal():
    if game['phase'] != 'question':
        return
    set_phase('reveal')
    q = current_question()
    for p in game['players'].values():
        answered = p['answer'] is not None
        ok, matches, total = check_answer(q, p['answer']) if answered else (False, 0, 0)
        p['score'] += p['gained']
        p['result'] = {
            'answered': answered, 'correct': ok, 'matches': matches, 'total_correct': total,
            'score_gained': p['gained'], 'total_score': p['score'],
            'correct_text': q['correct'][0] if q['type'] == 'text' else '',
        }
        if p['sid']:
            socketio.emit('answer_result', p['result'], room=p['sid'])
    socketio.emit('reveal_host', {'type': q['type'], 'correct': q['correct']}, room=HOST)


def ranking():
    return sorted(game['players'].values(), key=lambda p: p['score'], reverse=True)


def top(count):
    return [{'name': p['name'], 'score': p['score'], 'avatar': p['avatar']} for p in ranking()[:count]]


def show_podium():
    set_phase('podium')
    socketio.emit('show_podium', {'players': top(3)}, room=HOST)
    for rank, p in enumerate(ranking(), 1):
        if p['sid']:
            socketio.emit('player_podium_info', {'rank': rank, 'score': p['score']}, room=p['sid'])


# ---------- Connections: host ----------

def host_only(handler):
    def wrapped(*args):
        if is_host():
            return handler(*args)
        disconnect()
    wrapped.__name__ = handler.__name__
    return wrapped


@socketio.on('host_join')
@host_only
def host_join(data=None):
    join_room(HOST)
    emit('update_player_list', public_players())
    # After a page refresh the host returns to the same point in the game.
    phase = game['phase']
    if phase == 'countdown':
        emit('show_countdown', {'seconds': COUNTDOWN, 'image': image_url(current_question())})
    elif phase in ('question', 'reveal'):
        emit('new_question', {'question': question_data()})
        send_answer_count()
        if phase == 'reveal':
            q = current_question()
            emit('reveal_host', {'type': q['type'], 'correct': q['correct']})
    elif phase == 'leaderboard':
        emit('show_leaderboard', {'players': top(5)})
    elif phase == 'podium':
        emit('show_podium', {'players': top(3)})


@socketio.on('start_game')
@host_only
def start_game(data=None):
    if game['phase'] == 'lobby' and game['questions']:
        begin_countdown()


@socketio.on('reveal_request')
@host_only
def reveal_request(data=None):
    reveal()


@socketio.on('leaderboard_request')
@host_only
def leaderboard_request(data=None):
    if game['phase'] != 'reveal':
        return
    if game['index'] + 1 >= len(game['questions']):
        show_podium()
    else:
        set_phase('leaderboard')
        emit('show_leaderboard', {'players': top(5)}, room=HOST)


@socketio.on('next_question_from_leaderboard')
@host_only
def next_question(data=None):
    if game['phase'] == 'leaderboard':
        game['index'] += 1
        begin_countdown()


# ---------- Connections: players ----------

@socketio.on('player_join')
def player_join(data):
    data = data if isinstance(data, dict) else {}
    pin = str(data.get('pin', '')).strip()
    nick = ' '.join(str(data.get('nickname', '')).split())[:MAX_NICK]
    token = str(data.get('token', ''))[:64]
    if not game['pin'] and not other_games():
        emit('error_msg', {'msg': 'There is no game yet'})
        return
    if not pin and (other_games() or not game['pin']):
        emit('error_msg', {'msg': 'Enter the PIN'})
        return
    if pin and pin != game['pin']:
        for other in other_games():
            if other['pin'] == pin:
                emit('other_game', {'url': other['url'], 'pin': pin})
                return
        emit('error_msg', {'msg': 'Wrong PIN'})
        return
    if not nick or len(token) < 16:
        emit('error_msg', {'msg': 'Enter a nickname'})
        return

    players = game['players']
    for other_token, other in list(players.items()):
        if other_token != token and other['name'].lower() == nick.lower():
            if other['sid'] is not None or token in players:
                emit('error_msg', {'msg': 'This nickname is already taken'})
                return
            # The same person is back, e.g. in another browser, and the old connection is gone.
            players[token] = players.pop(other_token)

    restored = token in players
    if restored:
        player = players[token]
        if player['sid'] and player['sid'] != request.sid:
            sid_to_token.pop(player['sid'], None)
    else:
        avatars = game['theme'].get('avatars') or [None]
        player = players[token] = {'name': nick, 'score': 0, 'avatar': avatars[0], 'answer': None,
                                   'gained': 0, 'result': None, 'lost_at': 0.0}
    player['name'] = nick
    player['sid'] = request.sid
    sid_to_token[request.sid] = token
    join_room(PLAYERS)
    emit('join_success', {'theme': game['theme'], 'restored': restored, 'phase': game['phase'],
                          'pin': game['pin'], 'name': nick, 'avatar': player['avatar']})
    send_players()

    phase = game['phase']
    if phase == 'countdown':
        emit('player_prepare', {'image': image_url(current_question())})
    elif phase == 'question':
        emit('new_question', {'question': question_data(), 'answered': player['answer'] is not None})
        send_answer_count()
    elif phase == 'reveal' and player['result']:
        emit('answer_result', player['result'])
    elif phase == 'podium':
        emit('player_podium_info', {'rank': ranking().index(player) + 1, 'score': player['score']})


@socketio.on('disconnect')
def on_disconnect(reason=None):
    player = game['players'].get(sid_to_token.pop(request.sid, None))
    if player and player['sid'] == request.sid:
        player['sid'] = None
        player['lost_at'] = time.monotonic()
        send_players()


@socketio.on('set_avatar')
def set_avatar(data):
    player = game['players'].get(sid_to_token.get(request.sid))
    avatar = data.get('avatar_url') if isinstance(data, dict) else None
    if player and avatar in game['theme'].get('avatars', []):
        player['avatar'] = avatar
        send_players()


@socketio.on('submit_answer')
def submit_answer(data):
    """The result goes back to the phone as a receipt; without it the phone sends the answer again."""
    player = game['players'].get(sid_to_token.get(request.sid))
    if not player or not isinstance(data, dict):
        return {'ok': False, 'reason': 'join'}
    if game['phase'] != 'question' or data.get('qid') != game['qid']:
        return {'ok': False, 'reason': 'late'}
    if player['answer'] is not None:
        return {'ok': True}
    if data.get('answer') is None:
        return {'ok': False, 'reason': 'bad'}

    q = current_question()
    # The phone's own time counts, but only within a plausible network delay.
    server_time = time.monotonic() - game['started']
    try:
        phone_time = float(data.get('elapsed_ms')) / 1000
    except (TypeError, ValueError):
        phone_time = server_time
    if not phone_time >= 0:
        phone_time = server_time
    elapsed = min(max(phone_time, server_time - MAX_LAG, 0), server_time, q['time'])

    player['answer'] = data['answer']
    if check_answer(q, data['answer'])[0]:
        player['gained'] = int(q['points'] * (1.5 - elapsed / q['time']))
    send_answer_count()
    return {'ok': True}


def main():
    print(f'\n  Game:      http://{lan_address() or "localhost"}:{PORT}')
    print(f'  Host:      http://localhost:{PORT}/setup')
    print(f'  Password:  {HOST_PASSWORD}\n', flush=True)
    socketio.start_background_task(answer_discovery)
    socketio.start_background_task(look_for_others)
    socketio.run(app, host='0.0.0.0', port=PORT)


if __name__ == '__main__':
    main()
