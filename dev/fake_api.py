# 偽のAnthropic API。利用者が go と打つと execute_sql_query を呼び、ツールの結果を復唱する。
import json,http.server,os,uuid
class H(http.server.BaseHTTPRequestHandler):
    protocol_version='HTTP/1.1'
    def log_message(s,*a):pass
    def do_HEAD(s):s.send_response(200);s.send_header('content-length','0');s.end_headers()
    def do_GET(s):b=b'{}';s.send_response(200);s.send_header('content-length','2');s.end_headers();s.wfile.write(b)
    def do_POST(s):
        d=json.loads(s.rfile.read(int(s.headers.get('content-length',0))) or b'{}')
        if 'count_tokens' in s.path or 'messages' not in s.path:
            b=b'{"input_tokens":10}';s.send_response(200);s.send_header('content-type','application/json');s.send_header('content-length',str(len(b)));s.end_headers();s.wfile.write(b);return
        tools=[t.get('name','') for t in d.get('tools',[])];q=[t for t in tools if t.endswith('execute_sql_query')];w=[t for t in tools if t.endswith('execute_sql_change')];sy=[t for t in tools if 'sync' in t]
        res=[c for m in d['messages'] if isinstance(m['content'],list) for c in m['content'] if c.get('type')=='tool_result']
        open(os.environ['FLOG'],'a').write(json.dumps({'tools':q+w,'ntools':len(tools),'sync_visible':sy,'model':d.get('model'),'res':res},ensure_ascii=False)+'\n')
        # Claude Codeは利用者の文の後ろに別の文を足すことがある。最後の「go」がツールの結果より後かどうかで決める
        flat=[c if isinstance(c,dict) else {'type':'text','text':c} for m in d['messages'] for c in (m['content'] if isinstance(m['content'],list) else [m['content']])]
        go=max([i for i,c in enumerate(flat) if c.get('type')=='text' and c['text'].strip() in ('go','write')],default=-1);write=go>=0 and flat[go]['text'].strip()=='write';n=w if write else q
        done=max([i for i,c in enumerate(flat) if c.get('type')=='tool_result'],default=-1)
        if n and go>done: blk={'type':'tool_use','id':'toolu_'+uuid.uuid4().hex[:8],'name':n[0],'input':{}};delta={'type':'input_json_delta','partial_json':json.dumps({"connectionId":"dev-ask","queryText":"UPDATE orders SET status = 'claude' WHERE id = 2","expectedRowCount":1,"reason":"通しの試験"} if write else {"connectionId":"dev-ask","queryText":"SELECT count(*) FROM orders"})};stop='tool_use'
        else:
            txt='RESULT: '+json.dumps(res[-1]['content'],ensure_ascii=False)[:300] if res else 'no tool'
            blk={'type':'text','text':''};delta={'type':'text_delta','text':txt};stop='end_turn'
        ev=[('message_start',{'message':{'id':'msg_'+uuid.uuid4().hex[:12],'type':'message','role':'assistant','model':d.get('model'),'content':[],'stop_reason':None,'stop_sequence':None,'usage':{'input_tokens':1,'output_tokens':1}}}),('content_block_start',{'index':0,'content_block':blk}),('content_block_delta',{'index':0,'delta':delta}),('content_block_stop',{'index':0}),('message_delta',{'delta':{'stop_reason':stop,'stop_sequence':None},'usage':{'output_tokens':1}}),('message_stop',{})]
        if d.get('stream'):
            b=''.join('event: %s\ndata: %s\n\n'%(k,json.dumps({'type':k,**v})) for k,v in ev).encode();ct='text/event-stream'
        else:
            c=dict(blk);
            if stop=='tool_use':c['input']=json.loads(delta['partial_json'])
            else:c['text']=delta['text']
            b=json.dumps({**ev[0][1]['message'],'content':[c],'stop_reason':stop}).encode();ct='application/json'
        s.send_response(200);s.send_header('content-type',ct);s.send_header('content-length',str(len(b)));s.end_headers();s.wfile.write(b)
http.server.ThreadingHTTPServer(('127.0.0.1',8899),H).serve_forever()
