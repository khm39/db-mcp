"""本物のClaude Codeと偽のAnthropic APIで、承認フォーム、「セッション中は許可」、Escでの中断を通しで試す。
使い方: python3 dev/e2e_claude.py <作業フォルダ>   先に e2e_cli.py を同じフォルダで流しておく。claude と tmux が要る。"""
import glob, json, os, pathlib, shutil, subprocess, sys, time
from ttytool import Tty

WORK = os.path.abspath(sys.argv[1])
HOME = WORK + '/home'
PROJECT = WORK + '/proj'
CONNECTIONS = pathlib.Path(HOME, '.dbmcp/config/connections')
# フォームの選択肢まで下がるキー
PICK = {'once': [], 'session': ['Down'], 'deny': ['Down', 'Down']}


# ---- 画面 ----

def tmux(*args): return subprocess.run(['tmux', '-L', 'dbmcp-e2e', *args], capture_output=True, text=True).stdout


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
    records = [json.loads(line) for f in sorted(glob.glob(HOME + '/.dbmcp/logs/*/*.jsonl')) for line in open(f)]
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

def connection(name, permission):
    """dev-pg と同じDBへの接続先を、権限だけ変えて登録する。"""
    file = CONNECTIONS / (name + '.toml')
    if file.exists():
        return
    text = (CONNECTIONS / 'dev-pg.toml').read_text().replace('"dev-pg"', '"%s"' % name)
    for kind in ('read', 'change'):
        text = text.replace('\n%s = "%s"' % (kind, 'allow' if kind == 'read' else 'ask'), '\n%s = "%s"' % (kind, permission))
    file.write_text(text)
    env = {'PATH': os.environ['PATH'], 'HOME': HOME, 'LANG': 'C.UTF-8', 'TERM': 'xterm', 'JAVA_TOOL_OPTIONS': '-Duser.home=' + HOME}
    t = Tty([HOME + '/.dbmcp/bin/dbmcp', 'connection', 'approve', name], env)
    t.answer('承認しますか.*: ', 'y')
    t.answer('画面には出ません）: ', 'ro-secret-pw')
    t.answer('画面には出ません）: ', 'rw-secret-pw')
    assert t.finish() == 0, t.text


def prepare():
    os.makedirs(PROJECT, exist_ok=True)
    connection('dev-ask', 'ask')
    connection('dev-free', 'allow')
    # 初回の案内を済ませたことにする。mcpServers は dbmcp setup が書いたものを、そのまま使う。
    file = pathlib.Path(HOME, '.claude.json')
    settings = json.loads(file.read_text())
    assert 'dbmcp' in settings['mcpServers']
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


prepare()
api = subprocess.Popen([sys.executable, os.path.dirname(os.path.abspath(__file__)) + '/fake_api.py'], env={**os.environ, 'FLOG': WORK + '/fake.log'})
try:
    tmux('new-session', '-d', '-x', '130', '-y', '45', 'bash ' + WORK + '/run.sh')
    until(lambda: '❯' in screen(), '起動しない', 20)
    time.sleep(2)
    permissions()
    changes()
    escape()
    print('すべて成功')
finally:
    tmux('kill-server')
    api.terminate()
