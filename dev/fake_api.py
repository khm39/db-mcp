"""偽のAnthropic API。利用者が決まった言葉を打つとDB MCPのツールを呼び、結果が返るとそのまま復唱する。e2e_claude.py が使う。"""
import http.server, json, os, uuid

PORT = 8899
# 利用者の言葉 → 呼ぶツールと引数
CALLS = {
    'go': ('execute_sql_query', {'connectionId': 'dev-ask', 'queryText': 'SELECT count(*) FROM orders'}),
    'write': ('execute_sql_change', {'connectionId': 'dev-ask', 'queryText': "UPDATE orders SET status = 'claude' WHERE id = 2",
                                     'expectedRowCount': 1, 'reason': '通しの試験'}),
    'slow': ('execute_sql_change', {'connectionId': 'dev-free', 'queryText': "UPDATE orders SET status = 'slow' WHERE id = 3 AND pg_sleep(8) IS NOT NULL",
                                    'expectedRowCount': 1, 'reason': '途中で止める試験'}),
}


def answer(request):
    """返す中身（1つ）と、止まった理由。"""
    blocks = []
    for m in request['messages']:
        content = m['content'] if isinstance(m['content'], list) else [m['content']]
        blocks += [c if isinstance(c, dict) else {'type': 'text', 'text': c} for c in content]
    # Claude Codeは利用者の文の後ろに別の文を足すことがあるので、最後の言葉がツールの結果より後かどうかで決める。
    asked = max((i for i, b in enumerate(blocks) if b.get('type') == 'text' and b['text'].strip() in CALLS), default=-1)
    done = max((i for i, b in enumerate(blocks) if b.get('type') == 'tool_result'), default=-1)
    if asked > done:
        tool, arguments = CALLS[blocks[asked]['text'].strip()]
        name = next((t['name'] for t in request.get('tools', []) if t.get('name', '').endswith(tool)), None)
        if name:
            return {'type': 'tool_use', 'id': 'toolu_' + uuid.uuid4().hex[:8], 'name': name, 'input': arguments}, 'tool_use'
    result = 'RESULT: ' + json.dumps(blocks[done]['content'], ensure_ascii=False)[:300] if done >= 0 else 'no tool'
    return {'type': 'text', 'text': result}, 'end_turn'


def stream(message, block, stop):
    """message の中身を、少しずつ送る形に直す。"""
    if block['type'] == 'tool_use':
        empty, delta = {**block, 'input': {}}, {'type': 'input_json_delta', 'partial_json': json.dumps(block['input'])}
    else:
        empty, delta = {**block, 'text': ''}, {'type': 'text_delta', 'text': block['text']}
    events = [
        ('message_start', {'message': {**message, 'content': [], 'stop_reason': None}}),
        ('content_block_start', {'index': 0, 'content_block': empty}),
        ('content_block_delta', {'index': 0, 'delta': delta}),
        ('content_block_stop', {'index': 0}),
        ('message_delta', {'delta': {'stop_reason': stop, 'stop_sequence': None}, 'usage': {'output_tokens': 1}}),
        ('message_stop', {}),
    ]
    return ''.join('event: %s\ndata: %s\n\n' % (name, json.dumps({'type': name, **data})) for name, data in events)


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, *args): pass

    def reply(self, body, content_type='application/json'):
        body = body.encode()
        self.send_response(200)
        self.send_header('content-type', content_type)
        self.send_header('content-length', str(len(body)))
        self.end_headers()
        if self.command != 'HEAD':
            self.wfile.write(body)

    def do_HEAD(self): self.reply('')

    def do_GET(self): self.reply('{}')

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers.get('content-length', 0))) or b'{}')
        if 'count_tokens' in self.path or 'messages' not in self.path:
            return self.reply('{"input_tokens":10}')
        with open(os.environ['FLOG'], 'a') as f:
            names = [t.get('name', '') for t in request.get('tools', [])]
            f.write(json.dumps({'db-mcp': [n for n in names if 'db-mcp' in n], 'last': request['messages'][-1]}, ensure_ascii=False) + '\n')
        block, stop = answer(request)
        # 同じ番号を返すと、Claude Codeが前の答えと同じものとして扱う。
        message = {'id': 'msg_' + uuid.uuid4().hex[:12], 'type': 'message', 'role': 'assistant', 'model': request.get('model'), 'content': [block],
                   'stop_reason': stop, 'stop_sequence': None, 'usage': {'input_tokens': 1, 'output_tokens': 1}}
        if request.get('stream'):
            self.reply(stream(message, block, stop), 'text/event-stream')
        else:
            self.reply(json.dumps(message))


http.server.ThreadingHTTPServer(('127.0.0.1', PORT), Handler).serve_forever()
