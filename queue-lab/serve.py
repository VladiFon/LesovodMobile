"""Временный сервер на loopback. Один ответ намеренно теряется."""
import os
import sys
import socket
import sqlite3
import tempfile
import threading
from contextlib import closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import httpx
import uvicorn

root = tempfile.TemporaryDirectory()
db = Path(root.name)/'test.db'
os.environ.update(LESOVOD_APP_DIR=root.name, LESOVOD_STORAGE_DIR=root.name+'/storage',
                  LESOVOD_DB_PATH=str(db))
sys.path.insert(0, str(Path('lab-server/backend').resolve()))


def local(event, args):
    if event == 'socket.connect' and args[0].family in (socket.AF_INET,socket.AF_INET6):
        if args[1][0]!='127.0.0.1':
            raise RuntimeError('Только loopback')


sys.addaudithook(local)
from app import main, database, bot_scheduler_fon
import forest_map
import webext

main.signaly.zapustit_fon = bot_scheduler_fon.zapustit_fon = forest_map.warm_layer_cache = lambda *a: None
assert Path(database.DB_PATH)==db
database.init_db()
with closing(database.get_connection()) as conn:
    webext.create_sotrudnik(conn,'synthetic','123456','Стенд')
    conn.commit()


class Proxy(BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass

    def do_GET(self):
        if self.path == '/baseline':
            with closing(sqlite3.connect(db)) as conn:
                self.server.before = conn.execute('SELECT count(*) FROM mobile_receipts_v1').fetchone()[0]
            self.send_response(204)
            self.end_headers()
            return
        if self.path == '/check-breakdown':
            with closing(sqlite3.connect(db)) as conn:
                rows = conn.execute('SELECT detail_text,photo_path FROM breakdown_reports').fetchall()
                assert len(rows) == 1 and rows[0][0] == 'Lab'
                assert Path(rows[0][1]).read_bytes().startswith(b'\xff\xd8')
                assert conn.execute("SELECT count(*) FROM mobile_receipts_v1").fetchone()[0] == self.server.before + 2
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b'ONE_BREAKDOWN_ONE_PHOTO')
            return
        assert self.path == '/check'
        with closing(sqlite3.connect(db)) as conn:
            assert conn.execute('SELECT count(*) FROM raw_reports').fetchone()==(1,)
            assert conn.execute('SELECT count(*) FROM mobile_receipts_v1').fetchone()==(2,)
        assert len(list(Path(root.name).rglob('*.jpg')))==1
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b'ONE_REPORT_ONE_PHOTO')

    def do_POST(self):
        assert self.path in ['/api/auth/worker-login','/api/bot/photo','/api/bot/reports']
        headers = {k:self.headers[k] for k in ('Idempotency-Key','Authorization','Content-Type') if k in self.headers}
        if self.path.startswith('/api/bot/'):
            assert 'Idempotency-Key' in headers
        r=httpx.post('http://127.0.0.1:18091'+self.path,headers=headers,trust_env=False,
                     content=self.rfile.read(int(self.headers['Content-Length'])))
        if self.path.endswith('/reports') and r.is_success and not self.server.dropped:
            self.server.dropped=True
            self.close_connection=True
            return
        self.send_response(r.status_code)
        self.send_header('Content-Type','application/json')
        self.end_headers()
        self.wfile.write(r.content)


proxy=ThreadingHTTPServer(('127.0.0.1',18092),Proxy)
proxy.dropped=False
threading.Thread(target=proxy.serve_forever,daemon=True).start()
uvicorn.run(main.app,host='127.0.0.1',port=18091,access_log=False)
