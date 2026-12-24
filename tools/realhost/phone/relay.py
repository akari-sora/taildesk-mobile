# relay.py HOST PHONE_IP    lets a phone that is not in the tailnet reach a real TailRemote host, over the USB cable
# This computer has to be in the tailnet. Messages: phone -> adb reverse -> 127.0.0.1:18601 -> https://HOST:7443.
# Video and input: phone -> udprelay on the phone -> adb reverse -> 127.0.0.1:18600 -> UDP from here.
# The host sees this computer. Only the address in its answer is changed; nothing is stored. README.md says how to use it.
import http.client,json,re,socket,ssl,sys,threading,time
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
HOST,PHONE=sys.argv[1],sys.argv[2]; UDP_ON_PHONE=18610
udp=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
for o in (socket.SO_RCVBUF,socket.SO_SNDBUF): udp.setsockopt(socket.SOL_SOCKET,o,4<<20)
udp.bind(('',0)); target=[None]; tun=[None]; count=[0,0]; delay=[0.0]
def out():
    while True:
        b,a=udp.recvfrom(65535)
        if tun[0]:
            count[0]+=1
            try: tun[0].sendall(len(b).to_bytes(2,'big')+b)
            except OSError: tun[0]=None
def readn(s,n):
    d=b''
    while len(d)<n:
        r=s.recv(n-len(d))
        if not r: return None
        d+=r
    return d
def tunnel():
    l=socket.create_server(('127.0.0.1',18600))
    while True:
        s,_=l.accept(); s.setsockopt(socket.IPPROTO_TCP,socket.TCP_NODELAY,1); tun[0]=s; print('tunnel open',flush=True)
        while True:
            h=readn(s,2)
            if not h: break
            b=readn(s,int.from_bytes(h,'big'))
            if b is None: break
            if target[0]: count[1]+=1; udp.sendto(b,target[0])
        print('tunnel closed',count,flush=True)
class H(BaseHTTPRequestHandler):
    protocol_version='HTTP/1.1'
    def log_message(self,*a): pass
    def go(self):
        n=int(self.headers.get('Content-Length') or 0); body=self.rfile.read(n) if n else None
        c=http.client.HTTPSConnection(HOST,7443,timeout=12,context=ssl.create_default_context())
        h={'Origin':f'https://{HOST}:7443','Accept':'application/json'}
        for k in ('Content-Type','Cookie'):
            if self.headers.get(k): h[k]=self.headers[k]
        c.request(self.command,self.path,body,h); r=c.getresponse(); d=r.read()
        if self.path.startswith('/api/offer') and r.status==200:
            j=json.loads(d); lines=[]; first=None
            for x in j['sdp'].split('\r\n'):
                m=re.match(r'a=candidate:(\S+) (\d) (udp|UDP) (\d+) (\S+) (\d+) typ host',x)
                if x.startswith('a=candidate:'):
                    if m and m[5].startswith('100.') and not first:
                        first=(m[5],int(m[6])); x=x.replace(f' {m[5]} {m[6]} ',f' {PHONE} {UDP_ON_PHONE} ')
                    else: continue
                lines.append(x)
            target[0]=first; j['sdp']='\r\n'.join(lines); d=json.dumps(j).encode(); print('offer: target port',first and first[1],flush=True)
        print(self.command,re.sub(r'[0-9A-Fa-f-]{36}','ID',self.path),r.status,flush=True)
        self.send_response(r.status)
        for k,v in r.getheaders():
            if k.lower() in('content-type','set-cookie'): self.send_header(k,v)
        self.send_header('Content-Length',str(len(d))); self.end_headers(); self.wfile.write(d)
    do_GET=do_POST=do_DELETE=do_PUT=go
threading.Thread(target=out,daemon=True).start(); threading.Thread(target=tunnel,daemon=True).start()
ThreadingHTTPServer(('127.0.0.1',18601),H).serve_forever()
