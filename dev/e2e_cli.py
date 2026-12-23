"""setup から接続先の追加までを、本物の端末と同じように打って試す。使い方: python3 dev/e2e_cli.py <作業フォルダ>"""
import json, os, pathlib, subprocess, sys
sys.path.insert(0, str(pathlib.Path(__file__).parent))
from local_repo import build  # noqa: E402
from ttytool import Tty  # noqa: E402

work = pathlib.Path(sys.argv[1]).resolve()
home = work / 'home'
home.mkdir(parents=True, exist_ok=True)
jar = pathlib.Path(__file__).parent.parent / 'cli/target/dbmcp.jar'
env = {k: v for k, v in os.environ.items() if k in ('PATH', 'LANG', 'HTTPS_PROXY', 'https_proxy', 'JAVA_TOOL_OPTIONS')}
env.update(HOME=str(home), TERM='xterm', LANG='C.UTF-8', JAVA_TOOL_OPTIONS=env.get('JAVA_TOOL_OPTIONS', '') + ' -Duser.home=' + str(home))
settings = home / '.claude/settings.json'
settings.parent.mkdir(exist_ok=True)
settings.write_text('{\n  "model": "opus",\n  "permissions": {"deny": ["Read(./.env)"]},\n  "hooks": {"PreToolUse": [{"matcher": "Bash", "hooks": [{"type": "command", "command": "true"}]}]}\n}\n')
original = json.loads(settings.read_text())
dbmcp = str(home / '.dbmcp/bin/dbmcp')


def step(name):
    print('==', name, flush=True)


step('setup')
t = Tty(['java', '-jar', str(jar), 'setup'], env)
t.answer('行いますか', '')
assert t.finish() == 0, t.text
print(t.text)
s = json.loads(settings.read_text())
assert s['model'] == 'opus' and s['permissions']['deny'][0] == 'Read(./.env)' and len(s['hooks']['PreToolUse']) == 2
assert len(list(settings.parent.glob('settings.json.dbmcp-*.bak'))) == 1
assert json.loads((home / '.claude.json').read_text())['mcpServers']['dbmcp']['args'] == ['serve']

step('もう一度 setup')
t = Tty([dbmcp, 'setup'], env)
t.expect('変えるものはありません')
assert t.finish() == 0
assert subprocess.run([dbmcp, 'setup', '--check'], env=env, capture_output=True).returncode == 0

build(work / 'repo')
(home / '.dbmcp/config/settings.toml').write_text('[maven]\nrepository = "%s/"\n' % (work / 'repo').as_uri())

step('PostgreSQLの追加（ダウンロードから）')
t = Tty([dbmcp, 'connection', 'add'], env)
t.answer('名前（.*: ', 'dev-pg')
t.answer('番号: ', '1')
t.expect('ドライバ\n')
m = t.expect(r'(\d+)\. PostgreSQL（ダウンロードする）')
t.answer('番号: ', m.group(1))
t.answer('ダウンロードして登録しますか.*: ', 'y', 120)
t.answer('接続URL（.*: ', 'jdbc:postgresql://127.0.0.1:55432/shop?user=ro&password=x')
t.expect('パスワードらしい項目')
t.answer('接続URL（.*: ', 'jdbc:postgresql://127.0.0.1:55432/shop')
t.answer('ユーザー名（.*: ', 'ro')
t.answer(r'番号 \[1\]: ', '')
t.answer('画面には出ません）: ', 'ro-secret-pw')
t.answer(r'番号 \[1\]: ', '')
t.expect('使えるようになりました')
assert t.finish() == 0
assert 'ro-secret-pw' not in t.text
print(t.text)

step('MySQLの追加')
t = Tty([dbmcp, 'connection', 'add'], env)
t.answer('名前（.*: ', 'dev-my')
t.answer('番号: ', '1')
m = t.expect(r'(\d+)\. MySQL（ダウンロードする）')
t.answer('番号: ', m.group(1))
t.answer('ダウンロードして登録しますか.*: ', 'y', 120)
t.answer('接続URL（.*: ', 'jdbc:mysql://127.0.0.1:53306/shop?allowPublicKeyRetrieval=true&useSSL=false')
t.answer('ユーザー名（.*: ', 'ro')
t.answer(r'番号 \[1\]: ', '')
t.answer('画面には出ません）: ', 'ro-secret-pw')
t.answer(r'番号 \[1\]: ', '')
t.expect('使えるようになりました')
assert t.finish() == 0
print(t.text[t.text.index('入手元を調べて'):])

step('H2の追加と --write-test')
h2 = 'jdbc:h2:' + str(work / 'h2db') + ';AUTO_SERVER=TRUE'
t = Tty([dbmcp, 'driver', 'install', 'h2'], env)
t.answer('ダウンロードして登録しますか.*: ', 'y', 120)
assert t.finish() == 0
h2jar = next((home / '.dbmcp/drivers').glob('*/h2-*.jar'))
subprocess.run(['java', '-cp', str(h2jar), 'org.h2.tools.Shell', '-url', h2, '-user', 'sa', '-password', 'admin-pw', '-sql',
                "create user reader password 'reader-pw'; create table t(id int primary key, name varchar(20)); insert into t values (1, 'a'); grant select on schema public to reader"],
               env=env, check=True, capture_output=True)
t = Tty([dbmcp, 'connection', 'add'], env)
t.answer('名前（.*: ', 'dev-h2')
t.answer('番号: ', '1')
m = t.expect(r'(\d+)\. h2（登録済み）')
t.answer('番号: ', m.group(1))
t.answer('接続URL（.*: ', h2)
t.answer('ユーザー名（.*: ', 'reader')
t.answer(r'番号 \[1\]: ', '')
t.answer('画面には出ません）: ', 'reader-pw')
t.answer('登録しますか.*: ', 'y')
t.answer('ユーザー名（.*: ', 'sa')
t.answer(r'番号 \[1\]: ', '')
t.answer('画面には出ません）: ', 'admin-pw')
t.answer(r'番号 \[1\]: ', '')
t.answer('よいですか.*: ', 'y')
t.expect('使えるようになりました')
assert t.finish() == 0
print(t.text[t.text.index('登録しました'):])

step('一覧、doctor、手直しと承認')
print(subprocess.run([dbmcp, 'connection', 'list'], env=env, capture_output=True, text=True).stdout)
f = home / '.dbmcp/config/connections/dev-pg.toml'
f.write_text(f.read_text() + '\n[limits]\nmax_rows = 5\n')
r = subprocess.run([dbmcp, 'doctor', 'dev-pg'], env=env, capture_output=True, text=True)
assert r.returncode == 1 and 'dbmcp connection approve dev-pg' in r.stdout, r.stdout
t = Tty([dbmcp, 'connection', 'approve', 'dev-pg'], env)
t.expect(r'\+ limits.max_rows = 5')
t.answer('承認しますか.*: ', 'y')
assert t.finish() == 0
r = subprocess.run([dbmcp, 'doctor', 'dev-pg'], env=env, capture_output=True, text=True)
assert r.returncode == 0, r.stdout
print(r.stdout)
r = subprocess.run([dbmcp, 'connection', 'remove', 'dev-pg'], env=env, capture_output=True, text=True, stdin=subprocess.DEVNULL)
assert r.returncode == 1 and '端末でだけ' in r.stderr and f.exists()
print('すべて成功')
