"""本物のClaude Codeと偽のAnthropic APIで、承認フォームと「セッション中は許可」を通しで試す。
使い方: python3 dev/e2e_claude.py <作業フォルダ>   先に e2e_cli.py を同じフォルダで流しておく。claude と tmux が要る。"""
import glob, json, os, shutil, subprocess, sys, time
from ttytool import Tty
W = sys.argv[1]; H = W + '/home'
def tm(*a): return subprocess.run(['tmux', '-L', 'dbmcp-e2e', *a], capture_output=True, text=True).stdout
def screen(): return tm('capture-pane', '-p')
def keys(*ks):
    for k in ks: tm('send-keys', k); time.sleep(0.5)
def say(t): tm('send-keys', '-l', t); time.sleep(0.5); keys('Enter')
def log(): return [r for f in sorted(glob.glob(H + '/.dbmcp/logs/*/*.jsonl')) for l in open(f) if (r := json.loads(l)).get('connection') == 'dev-ask' and r.get('tool') in ('execute_sql_query', 'execute_sql_change') and 'phase' not in r]
def until(f, what, sec=12):
    end = time.time() + sec
    while time.time() < end:
        if f(): return
        time.sleep(0.2)
    raise SystemExit('失敗: ' + what + '\n' + screen())
form = lambda: 'この操作を許可しますか' in screen()
def prepare():
    os.makedirs(W + '/proj', exist_ok=True)
    env = {'PATH': os.environ['PATH'], 'HOME': H, 'LANG': 'C.UTF-8', 'TERM': 'xterm', 'JAVA_TOOL_OPTIONS': '-Duser.home=' + H}
    c = H + '/.dbmcp/config/connections/'
    if not os.path.exists(c + 'dev-ask.toml'):
        text = open(c + 'dev-pg.toml').read().replace('"dev-pg"', '"dev-ask"').replace('read = "allow"', 'read = "ask"')
        open(c + 'dev-ask.toml', 'w').write(text)
        t = Tty([H + '/.dbmcp/bin/dbmcp', 'connection', 'approve', 'dev-ask'], env)
        t.answer('承認しますか.*: ', 'y'); t.answer('画面には出ません）: ', 'ro-secret-pw'); t.answer('画面には出ません）: ', 'rw-secret-pw'); assert t.finish() == 0, t.text
    # 初回の案内を済ませたことにする。mcpServers は dbmcp setup が書いたものを、そのまま使う
    f = H + '/.claude.json'; j = json.load(open(f)); assert 'dbmcp' in j['mcpServers']
    j.update(hasCompletedOnboarding=True, theme='dark', customApiKeyResponses={'approved': ['sk-dummy'], 'rejected': []})
    j.setdefault('projects', {})[W + '/proj'] = {'hasTrustDialogAccepted': True, 'hasCompletedProjectOnboarding': True}
    json.dump(j, open(f, 'w'), indent=1)
    path = os.path.dirname(shutil.which('claude')) + ':' + os.path.dirname(shutil.which('java')) + ':/usr/bin:/bin'
    open(W + '/run.sh', 'w').write(f'''cd {W}/proj; exec env -i HOME={H} PATH={path} TERM=xterm-256color LANG=C.UTF-8 JAVA_TOOL_OPTIONS=-Duser.home={H} \\
  ANTHROPIC_BASE_URL=http://127.0.0.1:8899 ANTHROPIC_API_KEY=sk-dummy DISABLE_AUTOUPDATER=1 ENABLE_TOOL_SEARCH=false CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1 claude\n''')
W = os.path.abspath(W); H = W + '/home'; prepare()
start = len(log()); new = lambda: log()[start:]
PICK = {'once': [], 'session': ['Down'], 'deny': ['Down', 'Down']}
def answer(c):
    until(form, 'フォームが出ない'); time.sleep(0.7)
    for _ in range(3):  # 描かれた直後のキーは、取りこぼされることがある
        keys('Right')
        if '◯ 拒否' in screen(): break
    keys(*PICK[c], 'Enter')
    until(lambda: '❯ Accept' in screen(), 'Acceptに移らない'); keys('Enter')
def go(expected, choice=None, word='go'):
    n = len(new()); say(word)
    if choice: answer(choice)
    until(lambda: len(new()) > n or (not choice and form()), '呼び出しが記録されない')
    assert choice or not form(), 'フォームが出てしまった\n' + screen()
    r = new()[-1]; assert r['decision'] == expected, r
    time.sleep(1); print('  ', r['claudeSessionId'][:8], r['decision'], r.get('error', ''), flush=True); return r
fake = subprocess.Popen([sys.executable, os.path.dirname(os.path.abspath(__file__)) + '/fake_api.py'], env={**os.environ, 'FLOG': W + '/fake.log'})
try:
    tm('new-session', '-d', '-x', '130', '-y', '45', 'bash ' + W + '/run.sh'); until(lambda: '❯' in screen(), '起動しない', 20); time.sleep(2)
    print('拒否'); go('declined', 'deny')
    print('今回だけ → 次もフォームが出る'); go('once', 'once'); a = go('session', 'session')
    print('セッション中は許可 → 次はフォームなし'); b = go('session'); assert a['claudeSessionId'] == b['claudeSessionId']
    print('/clear → またフォームが出る'); say('/clear'); time.sleep(3); c = go('session', 'session'); assert c['claudeSessionId'] != a['claudeSessionId']
    print('新しい会話でもフォームなし'); go('session')
    print('変更 → フォームに件数が出る'); shown = []; look = form
    form = lambda: look() and (shown.append(screen()) or True)
    w = go('once', 'once', 'write'); assert w['committed'] and w['changedRows'] == 1, w
    assert any('データを変えます。1行' in x for x in shown), shown[-1]; print(shown[-1])
    print('すべて成功')
finally:
    tm('kill-server'); fake.terminate()
