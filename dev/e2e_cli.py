"""setup から接続先の追加までを、本物の端末と同じように打って試す。使い方: python3 dev/e2e_cli.py <作業フォルダ>"""
import json, os, pathlib, shutil, sqlite3, subprocess, sys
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

step('SQLiteの追加（ダウンロードから）')
db = work / '日本 語' / 'app.db'
db.parent.mkdir(exist_ok=True)
con = sqlite3.connect(db)
con.executescript("create table orders(id integer primary key, memo text); create view v as select id from orders; "
                  "with recursive n(i) as (select 1 union all select i+1 from n where i<20) insert into orders select i, 'メモ' || i from n;")
con.close()
before = db.read_bytes()
(work / 'not-a-db.db').write_text('これはDBではない')
t = Tty([dbmcp, 'connection', 'add'], env)
t.answer('名前（.*: ', 'dev-sqlite')
t.answer('番号: ', '1')
m = t.expect(r'(\d+)\. SQLite（ダウンロードする）')
t.answer('番号: ', m.group(1))
t.answer('ダウンロードして登録しますか.*: ', 'y', 120)
t.answer('DBのファイルの場所.*: ', str(work / 'nothing.db'))
t.expect('ファイルがありません')
t.answer('DBのファイルの場所.*: ', str(work / 'not-a-db.db'))
t.expect('SQLiteのDBではないか')
t.answer('DBのファイルの場所.*: ', str(db))
t.answer(r'番号 \[1\]: ', '2')  # アカウントは尋ねず、権限のひな型だけ
t.expect('データの変更は、件数が合わなければ取り消せます')
t.expect('書き込めないことを確かめました')
t.expect('使えるようになりました')
assert t.finish() == 0
print(t.text[t.text.index('入手元を調べて'):])
assert not (work / 'nothing.db').exists() and db.read_bytes() == before

step('H2の追加（ファイルを直接開く）')
h2 = 'jdbc:h2:' + str(work / 'h2db')
t = Tty([dbmcp, 'driver', 'install', 'h2'], env)
t.answer('ダウンロードして登録しますか.*: ', 'y', 120)
assert t.finish() == 0
h2jar = next((home / '.dbmcp/drivers').glob('*/h2-*.jar'))
subprocess.run(['java', '-cp', str(h2jar), 'org.h2.tools.Shell', '-url', h2, '-user', 'sa', '-password', 'admin-pw', '-sql',
                "create user reader password 'reader-pw'; create table t(id int primary key, name varchar(20)); insert into t values (1, 'a'); create view v as select id from t; "
                "grant select on schema public to reader"],
               env=env, check=True, capture_output=True)
shutil.copy(work / 'h2db.mv.db', work / 'h2server.mv.db')
before = (work / 'h2db.mv.db').read_bytes()


def add_h2(name, url, user, password):
    t = Tty([dbmcp, 'connection', 'add'], env)
    t.answer('名前（.*: ', name)
    t.answer('番号: ', '1')
    m = t.expect(r'(\d+)\. h2（登録済み）')
    t.answer('番号: ', m.group(1))
    t.answer('接続URL（.*: ', url)
    t.answer('ユーザー名（.*: ', user)
    t.answer(r'番号 \[1\]: ', '')
    t.answer('画面には出ません）: ', password)
    t.answer(r'番号 \[1\]: ', '')
    return t


t = add_h2('dev-h2', h2, 'reader', 'reader-pw')
t.expect('書き込めないことを確かめました')
t.expect('使えるようになりました')
assert t.finish() == 0
print(t.text[t.text.index('登録しました'):])

step('H2の管理者のアカウント')
t = add_h2('dev-h2sa', h2, 'sa', 'admin-pw')
t.expect('管理者のアカウントです')
t.answer('確認なしで読めるようにしますか.*: ', 'n')
t.expect('使えるようになりました')
assert t.finish() == 0
assert (work / 'h2db.mv.db').read_bytes() == before, '読むだけなら、ファイルは変わらない'

step('H2の追加（サーバーを通す）と --write-test')
t = add_h2('dev-h2server', 'jdbc:h2:' + str(work / 'h2server') + ';AUTO_SERVER=TRUE', 'reader', 'reader-pw')
t.answer('登録しますか.*: ', 'y')
t.answer('ユーザー名（.*: ', 'sa')
t.answer(r'番号 \[1\]: ', '')
t.answer('画面には出ません）: ', 'admin-pw')
t.answer('よいですか.*: ', 'y')
t.expect('使えるようになりました')
assert t.finish() == 0
print(t.text[t.text.index('登録しました'):])

step('一覧にないDB（MySQL）を、手元のjarで追加')
t = Tty([dbmcp, 'driver', 'add', str(pathlib.Path(__file__).parent / 'jars/mysql-connector-j-26.10.0.jar')], env)
t.answer('ドライバの名前.*: ', 'mysql')
t.expect('動くことを保証していません')
assert t.finish() == 0
t = Tty([dbmcp, 'connection', 'add'], env)
t.answer('名前（.*: ', 'dev-my')
t.answer('番号: ', '1')
m = t.expect(r'(\d+)\. mysql（登録済み）')
t.answer('番号: ', m.group(1))
t.answer('接続URL（.*: ', 'jdbc:mysql://127.0.0.1:53306/shop?allowPublicKeyRetrieval=true&useSSL=false')
t.answer('ユーザー名（.*: ', 'ro')
t.answer(r'番号 \[1\]: ', '')
t.answer('画面には出ません）: ', 'ro-secret-pw')
t.answer(r'番号 \[1\]: ', '')
t.expect('使えるようになりました')
assert t.finish() == 0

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
assert r.returncode == 0 and 'おすすめ: Claude CodeのBashのサンドボックス' in r.stdout, r.stdout
print(r.stdout)

step('書き込めるようにする')
f.write_text('# 自分で書いた説明\n' + f.read_text().replace('change = "deny"', 'change = "deny" # 注意', 1))
r = subprocess.run([dbmcp, 'connection', 'write', 'dev-pg'], env=env, capture_output=True, text=True, stdin=subprocess.DEVNULL)
assert r.returncode == 1 and '端末でだけ' in r.stderr


def write(name, user, password, choice, reply):
    t = Tty([dbmcp, 'connection', 'write', name], env)
    t.answer('ユーザー名（.*: ', user)
    t.answer(r'番号 \[1\]: ', '')
    t.answer('画面には出ません）: ', password)
    t.answer(r'番号 \[1\]: ', choice)
    t.expect(r'\+ write.user = ' + user)
    t.answer('この設定にしますか.*: ', reply)
    return t


saved = f.read_text()
t = write('dev-pg', 'rw', 'rw-secret-pw', '2', 'n')
assert t.finish() == 1 and f.read_text() == saved, 'やめたら元のまま'
t = write('dev-pg', 'rw', 'rw-secret-pw', '2', 'y')
t.expect('書き込み用アカウントで接続できました')
assert t.finish() == 0, t.text
print(t.text)
text = f.read_text()
assert text.startswith('# 自分で書いた説明') and 'change = "ask" # 注意' in text and 'max_rows = 5' in text and '[write]\nuser = "rw"' in text, text
t = Tty([dbmcp, 'connection', 'write', 'dev-pg'], env)
t.expect('登録済みです')
t.answer(r'番号 \[1\]: ', '3')
assert t.finish() == 0 and f.read_text() == text
t = write('dev-h2', 'sa', 'admin-pw', '1', '')
t.expect('表定義の変更は、この製品では取り消せません')
assert t.finish() == 0, t.text
t = Tty([dbmcp, 'connection', 'write', 'dev-h2server'], env)  # --write-test のために登録済み
t.answer(r'番号 \[1\]: ', '')
t.answer('この設定にしますか.*: ', '')
assert t.finish() == 0, t.text
p = home / '.dbmcp/config/connections/prod.toml'
p.write_text(text.replace('"dev-pg"', '"prod"').replace('"development"', '"production"').replace('"ask"', '"deny"').split('[write]')[0])
t = Tty([dbmcp, 'connection', 'approve', 'prod'], env)
t.answer('承認しますか.*: ', 'y')
t.answer('画面には出ません）: ', 'ro-secret-pw')
assert t.finish() == 0
t = Tty([dbmcp, 'connection', 'write', 'prod'], env)
t.expect('環境が本番なので')
assert t.finish() == 1
r = subprocess.run([dbmcp, 'connection', 'remove', 'dev-pg'], env=env, capture_output=True, text=True, stdin=subprocess.DEVNULL)
assert r.returncode == 1 and '端末でだけ' in r.stderr and f.exists()
print('すべて成功')
