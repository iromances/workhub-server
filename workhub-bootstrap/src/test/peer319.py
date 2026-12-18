"""仅监听本机。端口和一次性测试身份由父进程经匿名管道交换。"""
import http.server, json, os, sys, uuid, urllib.request, urllib.error, socket

config = json.loads(sys.stdin.readline())
from pathlib import Path
from datetime import datetime,timezone
state=Path(config['state']) if config.get('state') else None
tasks=json.loads(state.read_text()) if state and state.exists() else {}
def persist():
    if state:
        tmp=state.with_suffix('.tmp')
        tmp.write_text(json.dumps(tasks))
        tmp.replace(state)
def uid():
    return str(uuid.uuid4())

class Peer(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def respond(self, payload):
        raw = json.dumps(payload).encode()
        self.send_response(200)
        self.send_header("Content-Type","application/a2a+json")
        self.send_header("Content-Length",str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        assert self.headers["Authorization"] == "Bearer "+config["out"]
        assert self.headers["A2A-Version"] == "1.0"
        if self.path == "/.well-known/agent-card.json":
            mode=Path(config['mode']).read_text() if 'mode' in config else ''
            if mode=='delay':
                import time
                time.sleep(17)
                return
            if mode=='large':
                return self.respond(dict(data='a'*1048576))
            if mode=='fail':
                self.send_error(503)
                return
            if 'tenant' in config: assert self.headers.get('A2A-Tenant')==config['tenant']
            api=dict(url=base,protocolBinding='HTTP+JSON',protocolVersion='1.0')
            if 'tenant' in config:api['tenant']=config['tenant']
            if mode=='version':api['protocolVersion']='0.3'
            if mode=='address':api['url']=base+'/changed'
            if mode=='tenant':api['tenant']='different'
            return self.respond(dict(name="Synthetic evidence"+mode,version="1.0",capabilities={"pushNotifications":True},
                supportedInterfaces=[api],
                skills=[dict(id="unknown" if mode=="skill" else "check-evidence",name="check-evidence",description="synthetic only",tags=["demo"])],
                securitySchemes={"auth":{"httpAuthSecurityScheme":{"scheme":"bearer"}}}))
        task = tasks.get(self.path.split("?")[0].split("/")[-1])
        if task is None:
            self.send_error(404)
            return
        if 'mode' in config and Path(config['mode']).read_text()=='finished':
            ref=task['history'][0]['parts'][0]['data']['inputRef']
            assert ref=='demo-8'
            task['status']=dict(state='TASK_STATE_COMPLETED')
            task['artifacts']=[dict(artifactId=uid(),parts=[dict(data=dict(inputRef=ref,missing=[]))])]
            persist()
        if 'mode' in config and Path(config['mode']).read_text()=='conflict':
            return self.respond(dict(task,status=dict(state="TASK_STATE_CANCELED")))
        self.respond(task)

    def do_POST(self):
        assert self.headers["Authorization"] == "Bearer "+config["out"]
        assert self.headers["A2A-Version"] == "1.0"
        if 'tenant' in config:
            assert self.headers.get('A2A-Tenant')==config['tenant']
            if self.path.endswith('/pushNotificationConfigs'):
                self.send_error(501)
                return
            with open(config['received'],'a') as f:print('business',file=f)
        msg = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path.endswith("/pushNotificationConfigs"):
            task=msg["taskId"]
            assert task in tasks and msg["url"]==config["base"]+"/callbacks/"+msg["id"]
            opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
            for key,stage in [("bad","FAILED"),("ok","CANCELED"),("ok","CANCELED"),("ok","COMPLETED")]:
                bearer=msg["authentication"]["credentials"] if key=="ok" else uid()
                packet=dict(statusUpdate=dict(taskId=task,status=dict(state="TASK_STATE_"+stage)))
                req=urllib.request.Request(msg["url"],headers={"Authorization":"Bearer "+bearer,"Content-Type":"application/a2a+json"},data=json.dumps(packet).encode())
                try:
                    with opener.open(req,timeout=5) as response: code=response.status
                except urllib.error.HTTPError as err: code=err.code
                assert code==(204 if key=="ok" else 401)
                print(datetime.now(timezone.utc),os.getpid(),"callback",task,stage,code,file=sys.stderr,flush=True)
            return self.respond(dict(id=msg["id"],taskId=task))
        if self.path.endswith(":cancel"):
            task = tasks[self.path.split("?")[0].split("/")[-1].split(":")[0]]
            task["status"]["state"] = "TASK_STATE_CANCELED"
            persist()
            return self.respond(task)
        assert self.path == "/message:send"
        m = msg["message"]
        data = m["parts"][0]["data"]
        assert data["skill"]=="check-evidence" and msg["configuration"]["returnImmediately"]
        if "taskId" in m:
            t = tasks[m["taskId"]]
            assert t["contextId"] == m["contextId"] and t["status"]["state"] == "TASK_STATE_INPUT_REQUIRED"
        else:
            if "referenceTaskIds" in m:
                assert tasks[m["referenceTaskIds"][0]]["contextId"] == m["contextId"]
            t = dict(id=uid(),contextId=m.get("contextId",uid()))
            tasks[t["id"]]=t
        ref=data["inputRef"]
        t.setdefault("history",[]).append(m)
        t["status"]=dict(state="TASK_STATE_COMPLETED" if data["observedKeys"] else "TASK_STATE_INPUT_REQUIRED")
        if data["observedKeys"]:
            t["artifacts"]=[dict(artifactId=uid(),parts=[dict(data=dict(inputRef=ref,missing=sorted(set(data["checkKeys"])-set(data["observedKeys"]))))])]
        persist()
        print("peer RX",m["messageId"],"task",t["id"],t["status"]["state"],"count",len(tasks),datetime.now(timezone.utc),flush=True)
        if ref == "demo-99":
            self.connection.shutdown(socket.SHUT_RDWR)
            self.close_connection=True
            return
        self.respond(dict(task=t))

def call(path,body=None,actor="in",status=200,version="1.0"):
    opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
    headers={"Authorization":"Bearer "+config[actor],"A2A-Version":version,"Content-Type":"application/a2a+json"}
    req=urllib.request.Request(config["base"]+path,headers=headers,data=None if body is None else json.dumps(body).encode())
    try:
        with opener.open(req,timeout=5) as result:
            assert result.status==status
            return json.load(result)
    except urllib.error.HTTPError as err:
        assert err.code==status,(path,err.code,status)
        return json.load(err)

server=http.server.ThreadingHTTPServer(("127.0.0.1",int(config.get("port","0"))),Peer)
base="http://127.0.0.1:"+str(server.server_port)
if config.get('cert'):
    import ssl
    context=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(config['cert'],config['key'])
    server.socket=context.wrap_socket(server.socket,server_side=True)
    base=base.replace('http:','https:')
print(base,flush=True)
if config["role"]=="server":
    server.serve_forever()
else:
    msg=dict(message=dict(messageId=uid(),role="ROLE_USER",parts=[dict(data=dict(skill="check-evidence",inputRef="demo-7",checkKeys=["A"],observedKeys=[]))]),configuration=dict(returnImmediately=True))
    call("/message:send",msg,status=400,version="0.3")
    t=call("/message:send",msg)["task"]
    assert call("/message:send",msg)["task"]==t
    msg["message"]["parts"][0]["data"]["inputRef"]="demo-8"
    call("/message:send",msg,status=409)
    path="/tasks/"+t["id"]
    assert call(path,actor="other",status=404)==call("/tasks/"+uid(),actor="other",status=404)
    assert call(path+":cancel",{})["status"]["state"]=="TASK_STATE_CANCELED"
    call(path+":cancel",{},status=409)
    msg["message"]["messageId"]=uid()
    msg["configuration"]={}
    second=call("/message:send",msg)["task"]
    assert call("/tasks/"+second["id"])["artifacts"][0]["parts"][0]["data"]["missing"]==["A"]
    page=call("/tasks?pageSize=1")
    assert page["totalSize"]==2 and page["nextPageToken"]
    nextpage=call("/tasks?pageSize=1&pageToken="+page["nextPageToken"])
    assert page["tasks"][0]["id"]!=nextpage["tasks"][0]["id"]
    print("peer TX",os.getpid(),"task",t["id"],"cancel=confirmed",second["id"],"completed missing=A, pages=2, replay=stable, conflict=409, cross=404",flush=True)
