"""MCPのクライアントのふりをして、サーバーの全部のツール、承認フォーム、セッション中の許可を試す。
使い方: python3 dev/e2e_mcp.py <e2e_cli.py と同じ作業フォルダ>"""
import json, os, pathlib, queue, subprocess, sys, threading, time

work = pathlib.Path(sys.argv[1]).resolve()
home = work / 'home'
env = {'PATH': os.environ['PATH'], 'HOME': str(home), 'LANG': 'C', 'JAVA_TOOL_OPTIONS': '-Duser.home=' + str(home)}
p = subprocess.Popen([str(home / '.dbmcp/bin/dbmcp'), 'serve'], env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=open(work / 'serve.err', 'w'))
replies, forms, decision, lock = {}, [], [None], threading.Lock()
ready = threading.Condition()


def send(m):
    with lock:
        p.stdin.write((json.dumps(m, ensure_ascii=False) + '\n').encode())
        p.stdin.flush()


def reader():
    for line in p.stdout:
        m = json.loads(line)
        if m.get('method') == 'elicitation/create':
            forms.append(m['params'])
            d = decision[0]
            if d == 'ignore':  # 利用者がフォームに答えないまま
                continue
            send({'jsonrpc': '2.0', 'id': m['id'], 'result': {'action': 'accept', 'content': {'decision': d}} if d else {'action': 'cancel'}})
        elif 'id' in m:
            with ready:
                replies[m['id']] = m
                ready.notify_all()


threading.Thread(target=reader, daemon=True).start()
ids = [0]


def start(method, params):
    ids[0] += 1
    send({'jsonrpc': '2.0', 'id': ids[0], 'method': method, 'params': params})
    return ids[0]


def wait(i, timeout=30):
    with ready:
        assert ready.wait_for(lambda: i in replies, timeout), '答えがない: %d' % i
    r = replies[i]
    assert 'result' in r, r
    return r['result']


def tool(name, args, use=None, session=None):
    params = {'name': name, 'arguments': args}
    if use:
        params['_meta'] = {'claudecode/toolUseId': use}
        if session:
            assert wait(start('tools/call', {'name': 'sync_session', 'arguments': {'event': 'call', 'claudeSessionId': session, 'toolUseId': use}}))['content'][0]['text'] == '{}'
    return start('tools/call', params)


def ok(name, args, **kw):
    r = wait(tool(name, args, **kw))
    assert not r.get('isError'), r
    return json.loads(r['content'][0]['text'])


def bad(name, args, code, **kw):
    r = wait(tool(name, args, **kw))
    assert r.get('isError') and r['content'][0]['text'].startswith(code), r
    return r['content'][0]['text']


began = time.time()
init = wait(start('initialize', {'protocolVersion': '2025-11-25', 'capabilities': {'elicitation': {}}, 'clientInfo': {'name': 'e2e', 'version': '1'}}))
print('起動 %.1f秒' % (time.time() - began), init['serverInfo'], init['protocolVersion'])
send({'jsonrpc': '2.0', 'method': 'notifications/initialized'})
tools = wait(start('tools/list', {}))['tools']
assert len(tools) == 15
for t in tools:
    if t['name'] != 'sync_session':
        assert t['annotations']['readOnlyHint'] is (not t['name'].endswith('_change')) and t['annotations']['destructiveHint'] is (t['name'] == 'execute_sql_change') and len(t['description']) > 60 and len('mcp__dbmcp__' + t['name']) <= 128, t
print('ツールの一覧', len(json.dumps(tools, ensure_ascii=False)), '文字')

c = ok('list_database_connections', {})['connections']
assert {'dev-h2', 'dev-h2server', 'dev-my', 'dev-pg', 'dev-sqlite'} <= {x['connectionId'] for x in c} and all(x['usable'] for x in c), c
assert 'jdbc:' not in json.dumps(c) and '"ro"' not in json.dumps(c)
for name, schema in (('dev-pg', 'public'), ('dev-sqlite', 'main'), ('dev-h2', 'PUBLIC'), ('dev-h2server', 'PUBLIC'), ('dev-my', 'shop')):
    v = ok('test_database_connection', {'connectionId': name})
    assert v['connected'] and v['readAccount'] == 'verified', v
    assert ok('list_database_schemas', {'connectionId': name})['schemas']
    assert 'VIEW' in ok('list_schema_object_kinds', {'connectionId': name})['kinds']
    objects = ok('list_schema_objects', {'connectionId': name, 'schemaName': schema})['objects']
    table = 'T' if name.startswith('dev-h2') else 'orders'
    assert any(o['name'] == table for o in objects), objects
    d = ok('get_database_object_description', {'connectionId': name, 'objectName': table.lower(), 'schemaName': schema})
    assert d['primaryKey'] and 'unavailable' not in d, d
    assert ok('preview_table_data', {'connectionId': name, 'tableName': table, 'maxRowCount': 1})['rows']
    assert ok('search_database_objects', {'connectionId': name, 'namePattern': 'id', 'kind': 'COLUMN'})['objects']
    assert ok('execute_sql_query', {'connectionId': name, 'queryText': 'SELECT count(*) FROM ' + table + ' WHERE id > ?', 'queryParameters': [0]})['rows'][0][0] >= 1
    bad('execute_sql_query', {'connectionId': name, 'queryText': 'DELETE FROM ' + table + ' WHERE id = 1'}, 'NOT_A_READ')
    bad('execute_sql_query', {'connectionId': name, 'queryText': 'SELECT 1; DELETE FROM ' + table}, 'MULTIPLE_STATEMENTS')
r = ok('execute_sql_query', {'connectionId': 'dev-sqlite', 'queryText': 'SELECT id FROM orders ORDER BY id', 'maxRowCount': 10})
assert r['truncatedBy'] == 'maxRowCount' and ok('fetch_query_result', {'resultSetId': r['resultSetId'], 'offset': r['nextOffset']})['rows'][0] == [11]
print(bad('execute_sql_query', {'connectionId': 'dev-sqlite', 'queryText': 'PRAGMA table_info(orders)'}, 'UNCLASSIFIED'))
assert ok('execute_sql_query', {'connectionId': 'dev-sqlite', 'queryText': "SELECT * FROM pragma_table_info('orders')"})['rows']
print(bad('execute_sql_query', {'connectionId': 'dev-sqlite', 'queryText': 'SELECT nope FROM orders'}, 'SQL_ERROR'))
bad('execute_sql_query', {'connectionId': 'dev-h2sa', 'queryText': "SELECT FILE_WRITE('a', '/tmp/x')"}, 'UNCLASSIFIED')
print(bad('execute_sql_query', {'connectionId': 'dev-pg', 'queryText': 'SELECT nope FROM orders'}, 'SQL_ERROR'))
print(bad('execute_sql_query', {'connectionId': 'dev-pg', 'sql': 'SELECT 1'}, 'INVALID_ARGUMENT'))
bad('fetch_query_result', {'resultSetId': 'r-999', 'offset': 0}, 'RESULT_EXPIRED')

slow = tool('execute_sql_query', {'connectionId': 'dev-pg', 'queryText': 'SELECT pg_sleep(20)'})
time.sleep(1)
q = [x for x in ok('list_recent_sql_queries', {'connectionId': 'dev-pg'})['queries'] if x['status'] == 'running']
assert ok('cancel_sql_query', {'sessionId': q[0]['sessionId']})['stopped']
assert wait(slow)['content'][0]['text'].startswith('CANCELLED')


def last(name):
    """その接続先の、終わった最後の呼び出しの記録。"""
    lines = [json.loads(x) for f in (home / '.dbmcp/logs').glob('*/*.jsonl') for x in f.read_text().splitlines()]
    return max((x for x in lines if x.get('connection') == name and 'phase' not in x), key=lambda x: x['time'])


def cancelled(i, name):
    """クライアントから中断を知らせる。答えは返らず、すぐに止まる。"""
    time.sleep(1)
    send({'jsonrpc': '2.0', 'method': 'notifications/cancelled', 'params': {'requestId': i, 'reason': 'Esc'}})
    time.sleep(2)
    assert i not in replies
    r = last(name)
    assert r['error'] == 'CANCELLED' and r['cancelRequested'] and not r.get('committed'), r


cancelled(tool('execute_sql_query', {'connectionId': 'dev-pg', 'queryText': 'SELECT pg_sleep(20)'}), 'dev-pg')
assert not forms

# 変更。SQLiteとH2は確認なし、PostgreSQLは確認あり
can = {x['connectionId']: x['canWrite'] for x in c}
assert can['dev-sqlite'] and can['dev-h2'] and can['dev-h2server'] and can['dev-pg'] and not can['dev-my'] and not can['prod'], can
for name, table, column in (('dev-sqlite', 'orders', 'memo'), ('dev-h2', 't', 'name'), ('dev-h2server', 't', 'name')):
    up = {'connectionId': name, 'queryText': 'UPDATE %s SET %s = ? WHERE id = ?' % (table, column), 'queryParameters': ['変えた', 1]}
    look = {'connectionId': name, 'queryText': 'SELECT %s FROM %s WHERE id = 1' % (column, table)}
    before = ok('execute_sql_query', look)['rows']
    v = ok('preview_sql_change', up)
    assert v['changedRowCount'] == 1 and v['committed'] is False and len(v['sampleRows']) == 1 and '変えた' not in str(v['sampleRows']) and ok('execute_sql_query', look)['rows'] == before
    print(bad('execute_sql_change', {**up, 'expectedRowCount': 2, 'reason': '試験'}, 'ROW_COUNT_MISMATCH'))
    assert ok('execute_sql_query', look)['rows'] == before
    bad('execute_sql_change', {**up, 'expectedRowCount': 1, 'reason': '試験'}, 'PREVIEW_REQUIRED')
    ok('preview_sql_change', up)
    assert ok('execute_sql_change', {**up, 'expectedRowCount': 1, 'reason': '試験'})['committed']
    assert ok('execute_sql_query', look)['rows'] == [['変えた']]
r = ok('execute_sql_change', {'connectionId': 'dev-sqlite', 'queryText': 'INSERT INTO orders (memo) VALUES (?)', 'queryParameterSets': [['a'], ['b']], 'expectedRowCount': 2, 'reason': '試験'})
assert r['generatedKeys']['rows'] == [[21], [22]], r
bad('execute_sql_change', {'connectionId': 'dev-sqlite', 'queryText': 'DELETE FROM orders WHERE id = 1', 'reason': 'x'}, 'INVALID_ARGUMENT')
bad('execute_sql_change', {'connectionId': 'dev-sqlite', 'queryText': 'DELETE FROM orders WHERE id = ?', 'queryParameterSets': [1], 'expectedRowCount': 1, 'reason': 'x'}, 'INVALID_ARGUMENT')
bad('preview_sql_change', {'connectionId': 'dev-h2', 'queryText': 'DROP TABLE t'}, 'PREVIEW_UNAVAILABLE')
bad('execute_sql_change', {'connectionId': 'prod', 'queryText': 'DELETE FROM orders WHERE id = 1', 'expectedRowCount': 1, 'reason': 'x'}, 'NOT_PERMITTED')
assert not forms
bad('execute_sql_change', {'connectionId': 'dev-sqlite', 'queryText': 'DELETE FROM orders', 'expectedRowCount': 22, 'reason': 'x'}, 'APPROVAL_DECLINED')
assert len(forms) == 1 and '22 行' in forms[0]['message'], forms
bad('execute_sql_change', {'connectionId': 'dev-h2', 'queryText': 'DROP TABLE t', 'reason': 'x'}, 'APPROVAL_DECLINED')
assert ' 行が消えます。取り消せません' in forms.pop()['message']
decision[0] = 'session'
one = {'connectionId': 'dev-pg', 'queryText': "UPDATE orders SET status = 'e2e' WHERE id = 1", 'expectedRowCount': 1, 'reason': '試験の変更'}
ok('execute_sql_change', one, use='w1', session='W')
print(forms[1]['message'])
ok('execute_sql_change', one, use='w2', session='W')
assert len(forms) == 2 and len(forms[1]['requestedSchema']['properties']['decision']['oneOf']) == 3
decision[0] = None
bad('execute_sql_change', {**one, 'queryText': "UPDATE orders SET status = 'e2e'", 'expectedRowCount': 5000}, 'TOO_MANY_ROWS', use='w3', session='W')
assert len(forms) == 2, '上限を超える変更では、人を呼ばない'
decision[0] = 'ignore'
cancelled(tool('execute_sql_change', one), 'dev-pg')
assert len(forms) == 3 and not list((home / '.dbmcp/pending').glob('*'))
decision[0] = None
forms.clear()
bad('execute_sql_query', {'connectionId': 'dev-h2sa', 'queryText': 'SELECT 1'}, 'APPROVAL_DECLINED')
assert len(forms) == 1, '管理者のアカウントでは確かめる'
forms.clear()
print('14個のツール: 成功')

bad('sync_session', {'event': 'call', 'claudeSessionId': 'S1', 'toolUseId': 'x'}, 'NOT_PERMITTED', use='toolu_ai')
f = home / '.dbmcp/config/connections/dev-pg.toml'
saved = f.read_text()
f.write_text(saved.replace('read = "allow"', 'read = "ask"'))
bad('execute_sql_query', {'connectionId': 'dev-pg', 'queryText': 'SELECT 1'}, 'CONFIG_CHANGED')
sys.path.insert(0, str(pathlib.Path(__file__).parent))
from ttytool import Tty  # noqa: E402
cli_env = {**env, 'TERM': 'xterm', 'LANG': 'C.UTF-8'}


def approve():
    t = Tty([str(home / '.dbmcp/bin/dbmcp'), 'connection', 'approve', 'dev-pg'], cli_env)
    t.answer('承認しますか.*: ', 'y')
    assert t.finish() == 0


approve()
sql = {'connectionId': 'dev-pg', 'queryText': 'SELECT 1'}
decision[0] = 'once'
ok('execute_sql_query', sql)
assert len(forms) == 1 and len(forms[0]['requestedSchema']['properties']['decision']['oneOf']) == 2
print(forms[0]['message'])
decision[0] = 'session'
ok('execute_sql_query', sql, use='t1', session='S1')
assert len(forms) == 2 and len(forms[1]['requestedSchema']['properties']['decision']['oneOf']) == 3
ok('execute_sql_query', sql, use='t2', session='S1')
assert len(forms) == 2, 'セッション中は尋ねない'
decision[0] = 'deny'
bad('execute_sql_query', sql, 'APPROVAL_DECLINED', use='t3')
assert len(forms) == 3, '知らせがなければ、許可を使わない'
bad('execute_sql_query', sql, 'APPROVAL_DECLINED', use='t4', session='S2')
wait(start('tools/call', {'name': 'sync_session', 'arguments': {'event': 'end', 'claudeSessionId': 'S1'}}))
bad('execute_sql_query', sql, 'APPROVAL_DECLINED', use='t5', session='S1')
decision[0] = None
bad('execute_sql_query', sql, 'APPROVAL_DECLINED')
assert len(forms) == 6
f.write_text(saved)
approve()
ok('execute_sql_query', sql)
print('承認フォームとセッション中の許可: 成功')

children = subprocess.run(['pgrep', '-P', str(p.pid)], capture_output=True, text=True).stdout.split()
assert children
p.stdin.close()
assert p.wait(5) == 0
time.sleep(1)
left = [x for x in children if pathlib.Path('/proc/' + x).exists()]
assert not left, 'ドライバ用プロセスが残った: %s' % left
log = subprocess.run([str(home / '.dbmcp/bin/dbmcp'), 'log', '--connection', 'dev-pg', '--count', '6'], env=cli_env, capture_output=True, text=True).stdout
print(log)
assert '終わりを記録する前' not in log
log = subprocess.run([str(home / '.dbmcp/bin/dbmcp'), 'log', '--connection', 'dev-sqlite', '--count', '4'], env=cli_env, capture_output=True, text=True).stdout
print(log)
assert '理由: 試験' in log and '2行を変更' in log and '値と変更前の行: ~/.dbmcp/changes/' in log
kept = [json.loads(x) for x in max((home / '.dbmcp/changes').glob('*/*.jsonl'), key=lambda f: f.stat().st_mtime).read_text().splitlines()]
print(kept)
assert kept[0]['connection'] == 'dev-pg' and kept[1]['columns'] and kept[2][0] == 1
print('すべて成功')
