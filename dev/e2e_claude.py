"""本物のClaude Codeと偽のAnthropic APIで、承認フォーム、「セッション中は許可」、Escでの中断を通しで試す。リリースの前に流す。
使い方: ./gradlew claudeE2e   claude、tmux、python3、Docker が要る。"""
import glob, json, os, pathlib, re, shutil, subprocess, sys, tempfile, time
from ttytool import Tty

JAR, DRIVER, SQL = sys.argv[1:]
WORK = tempfile.mkdtemp(prefix='db-mcp-claude-')
HOME = WORK + '/home'
PROJECT = WORK + '/proj'
CONNECTIONS = pathlib.Path(HOME, '.db-mcp/config/connections')
DB_MCP = HOME + '/.db-mcp/bin/db-mcp'
ENV = {'PATH': os.environ['PATH'], 'HOME': HOME, 'LANG': 'C.UTF-8', 'TERM': 'xterm', 'JAVA_TOOL_OPTIONS': '-Duser.home=' + HOME}
# フォームの選択肢まで下がるキー
PICK = {'once': [], 'session': ['Down'], 'deny': ['Down', 'Down']}


# ---- 画面 ----

def tmux(*args): return subprocess.run(['tmux', '-L', 'db-mcp-e2e', *args], capture_output=True, text=True).stdout


def screen(): return tmux('capture-pane', '-p')


def keys(*names):
    for name in names:
        tmux('send-keys', name)
        time.sleep(0.5)


def say(text):
    tmux('send-keys', '-l', text)
    time.sleep(0.5)
    keys('Enter')


def until(condition, what, seconds=12):
    end = time.time() + seconds
    while time.time() < end:
        if condition():
            return
        time.sleep(0.2)
    raise SystemExit('失敗: ' + what + '\n' + screen())


def form(): return 'この操作を許可しますか' in screen()


def answer(choice):
    """フォームに答え、答える前の画面を返す。"""
    until(form, 'フォームが出ない')
    time.sleep(0.7)
    shown = screen()
    for _ in range(3):  # 描かれた直後のキーは、取りこぼされることがある
        keys('Right')
        if '◯ 拒否' in screen():
            break
    keys(*PICK[choice], 'Enter')
    until(lambda: '❯ Accept' in screen(), 'Acceptに移らない')
    keys('Enter')
    return shown


# ---- 記録 ----

def log():
    """終わった呼び出しの記録。"""
    records = [json.loads(line) for f in sorted(glob.glob(HOME + '/.db-mcp/logs/*/*.jsonl')) for line in open(f)]
    return [r for r in records if r.get('connection') in ('dev-ask', 'dev-free') and r['tool'].startswith('execute_') and 'phase' not in r]


def go(decision, choice=None, word='go'):
    """ツールを1回呼ばせ、その記録と、出たフォームの画面を返す。choice がなければ、フォームは出ないはず。"""
    before, shown = len(log()), None
    say(word)
    if choice:
        shown = answer(choice)
    until(lambda: len(log()) > before or (not choice and form()), '呼び出しが記録されない')
    assert choice or not form(), 'フォームが出てしまった\n' + screen()
    r = log()[-1]
    assert r['decision'] == decision, r
    time.sleep(1)
    print('  ', r['claudeSessionId'][:8], r['decision'], r.get('error', ''), flush=True)
    return r, shown


# ---- 準備 ----

def docker(*args): return subprocess.run(['docker', *args], check=True, capture_output=True, text=True).stdout.strip()


def database():
    """使い捨てのPostgreSQLを始め、コンテナの番号と接続URLを返す。"""
    container = docker('run', '-d', '--rm', '-e', 'POSTGRES_USER=admin', '-e', 'POSTGRES_PASSWORD=admin-pw', '-e', 'POSTGRES_DB=postgres',
                       '-p', '127.0.0.1::5432', '-v', SQL + ':/docker-entrypoint-initdb.d/shop.sql:ro', 'postgres:16-alpine')
    # 準備の間だけ動く一時のサーバーは、TCPでは受け付けない
    until(lambda: subprocess.run(['docker', 'exec', container, 'pg_isready', '-h', '127.0.0.1'], capture_output=True).returncode == 0, 'DBが始まらない', 60)
    return container, 'jdbc:postgresql://127.0.0.1:%s/shop' % docker('port', container, '5432').splitlines()[0].rsplit(':', 1)[1]


def db_mcp(*args): return Tty([DB_MCP, *args], ENV)


def done(t):
    assert t.finish() == 0, t.text


def connection(name, permission):
    """dev-pg と同じDBへの接続先を、読み取りとデータの変更の権限だけ変えて登録する。"""
    text = (CONNECTIONS / 'dev-pg.toml').read_text().replace('"dev-pg"', '"%s"' % name)
    text, n = re.subn(r'^(read|change) = "\w+"', r'\1 = "%s"' % permission, text, flags=re.M)
    assert n == 2, text
    (CONNECTIONS / (name + '.toml')).write_text(text)
    t = db_mcp('connection', 'review', name)
    t.answer('承認しますか.*: ', 'y')
    t.answer('画面には出ません）: ', 'ro-secret-pw')
    t.answer('画面には出ません）: ', 'rw-secret-pw')
    done(t)


def install(url):
    """利用者と同じ手順で、DB MCP を入れて接続先を登録する。"""
    t = Tty(['java', '-jar', JAR, 'setup', '--client', 'claude-code'], ENV)
    t.answer('行いますか', '')
    done(t)
    t = db_mcp('driver', 'add', DRIVER)
    t.answer('ドライバの名前.*: ', 'postgresql')
    done(t)
    t = db_mcp('connection', 'add')
    t.answer('名前（.*: ', 'dev-pg')
    t.answer('番号: ', '1')
    t.answer('番号: ', t.expect(r'(\d+)\. postgresql（登録済み）').group(1))
    t.answer('接続URL（.*: ', url)
    t.answer('ユーザー名（.*: ', 'ro')
    t.answer(r'番号 \[1\]: ', '')
    t.answer('画面には出ません）: ', 'ro-secret-pw')
    t.answer(r'番号 \[1\]: ', '3')
    t.answer('ユーザー名（.*: ', 'rw')
    t.answer(r'番号 \[1\]: ', '')
    t.answer('画面には出ません）: ', 'rw-secret-pw')
    t.expect('使えるようになりました')
    done(t)
    connection('dev-ask', 'ask')
    connection('dev-free', 'allow')


def prepare(url):
    os.makedirs(HOME)
    os.makedirs(PROJECT)
    install(url)
    # 初回の案内を済ませたことにする。mcpServers は db-mcp setup が書いたものを、そのまま使う。
    file = pathlib.Path(HOME, '.claude.json')
    settings = json.loads(file.read_text())
    assert 'db-mcp' in settings['mcpServers']
    settings.update(hasCompletedOnboarding=True, theme='dark', customApiKeyResponses={'approved': ['sk-dummy'], 'rejected': []})
    settings.setdefault('projects', {})[PROJECT] = {'hasTrustDialogAccepted': True, 'hasCompletedProjectOnboarding': True}
    file.write_text(json.dumps(settings, indent=1))
    path = ':'.join([os.path.dirname(shutil.which('claude')), os.path.dirname(shutil.which('java')), '/usr/bin', '/bin'])
    pathlib.Path(WORK, 'run.sh').write_text(f'''cd {PROJECT}; exec env -i HOME={HOME} PATH={path} TERM=xterm-256color LANG=C.UTF-8 JAVA_TOOL_OPTIONS=-Duser.home={HOME} \\
  ANTHROPIC_BASE_URL=http://127.0.0.1:8899 ANTHROPIC_API_KEY=sk-dummy DISABLE_AUTOUPDATER=1 ENABLE_TOOL_SEARCH=false CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1 claude
''')


# ---- 試験 ----

def permissions():
    print('拒否')
    go('declined', 'deny')
    print('今回だけ → 次もフォームが出る')
    go('once', 'once')
    first, _ = go('session', 'session')
    print('セッション中は許可 → 次はフォームなし')
    assert go('session')[0]['claudeSessionId'] == first['claudeSessionId']
    print('/clear → またフォームが出る')
    say('/clear')
    time.sleep(3)
    assert go('session', 'session')[0]['claudeSessionId'] != first['claudeSessionId']
    print('新しい会話でもフォームなし')
    go('session')


def changes():
    print('変更 → フォームに件数が出る')
    r, shown = go('once', 'once', 'write')
    assert r['committed'] and r['changedRows'] == 1, r
    assert 'データを変えます。1 行' in shown, shown
    print(shown)


def escape():
    print('変更の途中でEsc → 確定しない')
    before = len(log())
    say('slow')
    time.sleep(3)
    began = time.time()
    keys('Escape')
    until(lambda: len(log()) > before, 'Escが届かない', 4)
    r = log()[-1]
    assert r['error'] == 'CANCELLED' and r['cancelRequested'] and not r.get('committed'), r
    print('   %.1f秒で止まった' % (time.time() - began))


container, url = database()
api = None
try:
    prepare(url)
    api = subprocess.Popen([sys.executable, os.path.dirname(os.path.abspath(__file__)) + '/fake_api.py'], env={**os.environ, 'FLOG': WORK + '/fake.log'})
    tmux('new-session', '-d', '-x', '130', '-y', '45', 'bash ' + WORK + '/run.sh')
    until(lambda: '❯' in screen(), '起動しない', 20)
    time.sleep(2)
    permissions()
    changes()
    escape()
    print('すべて成功')
finally:
    tmux('kill-server')
    if api:
        api.terminate()
    docker('rm', '-f', container)
# 失敗したときは、調べられるように残す
shutil.rmtree(WORK)
