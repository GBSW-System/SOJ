"""Run the real SOJ HTTP app against a fresh PostgreSQL schema, fake Core and a non-executing DMOJ peer."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone, timedelta
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import math
import os
from pathlib import Path
import re
import secrets
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import uuid
import zlib

ROOT = Path(__file__).resolve().parents[1]
HOST = '127.0.0.1'
WORKER_KEY = secrets.token_hex(24)
SERVICE_KEY = secrets.token_hex(24)
SOURCE = '# fixed fixture, never executed'
SCHEMA = 'exam_check_' + secrets.token_hex(8)
BENCHMARK = '--benchmark' in sys.argv
COUNT = 48 if BENCHMARK else 6
STUDENTS = list(range(101, 101 + COUNT))
TOKENS = {'sbe_dlg_' + secrets.token_urlsafe(32): i for i in [1, 2, 99, *STUDENTS]}
BEARER = {i: 'Bearer ' + key for key, i in TOKENS.items()}
REVOKED = set()


def sql(command):
    match = re.fullmatch(r'jdbc:postgresql://127\.0\.0\.1:(\d{1,5})/soj_test',
                         os.environ['SPRING_DATASOURCE_URL'])
    if not match:
        raise ValueError("Use a dedicated loopback PostgreSQL database named soj_test")
    return subprocess.check_output(
        ['psql', '-XqAt', '-v', 'ON_ERROR_STOP=1', '-h', HOST, '-p', match[1], '-d', 'soj_test',
         '-U', os.environ['SPRING_DATASOURCE_USERNAME'], '-c', f'SET client_min_messages TO warning; SET search_path TO {SCHEMA}; ' + command],
        env=dict(PATH=os.environ['PATH'], PGPASSWORD=os.environ['SPRING_DATASOURCE_PASSWORD']),
        text=True).strip()


class Server(ThreadingHTTPServer):
    request_queue_size = 128


class Core(BaseHTTPRequestHandler):
    calls = 0
    deny_after = None
    pages = []
    protocol_version = 'HTTP/1.1'

    def log_message(self, *args):
        pass

    def reply(self, status, data):
        raw = json.dumps(data).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_POST(self):
        if self.headers.get('Transfer-Encoding') == 'chunked':
            chunks = []
            while size := int(self.rfile.readline().strip(), 16):
                chunks.append(self.rfile.read(size))
                self.rfile.readline()
            self.rfile.readline()
            data = json.loads(b''.join(chunks) or '{}')
        else:
            data = json.loads(self.rfile.read(int(self.headers.get('Content-Length', 0))) or '{}')
        who = TOKENS.get(data.get('token'))
        path = self.path.removeprefix('/api/sbe/service-account/')
        if self.headers.get('Authorization') != 'Bearer ' + SERVICE_KEY:
            return self.reply(401, {})
        if path == 'delegations/resolve':
            if not who or data.get('scope') not in (['groups.teach'] if who <= 2 else ['groups.self', 'oj.self']):
                return self.reply(403, {})
            return self.reply(200, dict(serviceId=5, userId=who, isStudent=who > 2))
        if path == 'delegations/directory/my-selections':
            Core.calls += 1
            keys = [] if who in REVOKED or who not in STUDENTS else ['check',*[f'history{i}' for i in range(1,13)]]
            return self.reply(200, dict(selectionIds=keys))
        if path == 'delegations/directory/selections/resolve' or path.endswith('/members'):
            Core.calls += 1
            # A service bearer alone never authorizes the interactive teacher flow.
            if who != 1 or data.get('token') != BEARER[1][7:]:
                return self.reply(403, {})
            if 'resolve' in path and (data.get('groupIds') != [21, 22] or data.get('userIds') != [101]):
                return self.reply(403, {})
            after = data.get('afterId', 0)
            Core.pages.append(('create' if 'resolve' in path else 'read', who, after))
            if after == Core.deny_after:
                return self.reply(403, {})
            ids = [u for u in STUDENTS if u > after and u not in REVOKED]
            page = ids[:25 if BENCHMARK else 3]
            return self.reply(200, dict(selectionId='check' if 'resolve' in path else path.split('/')[-2], items=[dict(userId=i, name=f'S{i}') for i in page],
                                        nextAfterId=page[-1] if len(ids) > len(page) else None))
        if path.endswith('/search'):
            return self.reply(200, dict(items=[dict(groupId=21, name='Group 21', kind='CLASS')]))
        return self.reply(200, {})

    do_PUT = do_POST


def request(port, user, method, path, body=None, expected=200, key=None):
    headers = {'Content-Type': 'application/json'}
    if user:
        headers['Authorization'] = BEARER[user]
    if key:
        headers['Idempotency-Key'] = key
    client = HTTPConnection(HOST, port, timeout=20)
    try:
        client.request(method, '/api/soj/' + path, None if body is None else json.dumps(body), headers)
        res = client.getresponse()
        raw = res.read()
        if res.status not in (expected if isinstance(expected, tuple) else [expected]):
            raise AssertionError(f'{method} {path} user {user}: expected {expected}, received {res.status}: {raw[:250]!r}')
        return json.loads(raw) if raw else {}
    finally:
        client.close()


def grade(judge, code, count, wrong=False):
    # Confirm the wire protocol and job identity without evaluating, compiling or forwarding any submission.
    with socket.create_connection((HOST, judge), timeout=15) as sock:
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        stream = sock.makefile('rb')

        def send(**obj):
            blob = zlib.compress(json.dumps(obj).encode())
            sock.sendall(struct.pack('!I', len(blob)) + blob)

        def get():
            size, = struct.unpack('!I', stream.read(4))
            assert size <= 1048576
            return json.loads(zlib.decompress(stream.read(size)))

        send(name='handshake', key=WORKER_KEY, id='soj-local', problems=[[code, 1]], executors={'PY3': []})
        assert get()['name'] == 'handshake-success'
        seen = set()
        while len(seen) < count:
            job = get()
            if job['name'] == 'ping':
                send(name='ping-response')
                continue
            assert job['name'] == 'submission-request' and job['problem-id'] == code
            assert job['source'] == SOURCE and job['meta']['in-contest'] == 1
            identity = job['submission-id']
            assert identity not in seen
            seen.add(identity)
            for stage in ['submission-acknowledged', 'grading-begin', 'test-case-status', 'grading-end']:
                args = {'submission-id': identity, 'name': stage}
                if stage == 'test-case-status':
                    args['cases'] = [dict(position=1, status=int(wrong), time=.01, memory=2048)]
                send(**args)
        stream.close()


def measure(name, users, callback):
    def one(user):
        start = time.perf_counter()
        value = callback(user)
        return (time.perf_counter() - start) * 1000, value
    with ThreadPoolExecutor(max_workers=24) as pool:
        results = list(pool.map(one, users))
    ms = sorted(row[0] for row in results)
    print(f'{name}: n={len(ms)} p50={ms[math.ceil(.5*len(ms))-1]:.2f} p95={ms[math.ceil(.95*len(ms))-1]:.2f} ms errors=0')
    return [row[1] for row in results]


def run(port, judge, root, end_seconds=90):
    def api(*args, **kwargs):
        return request(port, *args, **kwargs)

    selection = dict(groupIds=[21, 22], userIds=[101], excludeUserIds=[], name='exam cohort', mode='SNAPSHOT')
    Core.pages.clear()
    group = api(1, 'POST', 'teaching/groups', selection, 201)
    assert len(group['items']) == COUNT
    if not BENCHMARK:
        assert Core.pages == [('create', 1, 0), ('read', 1, 103)]
        path = 'teaching/groups/' + str(group['id'])
        Core.pages.clear()
        api(2, 'GET', path, expected=403)
        assert not Core.pages
        # Rotate the delegation after creation. Reusing the original bearer must fail on every page.
        replacement = 'sbe_dlg_' + secrets.token_urlsafe(32)
        TOKENS[replacement] = 1
        BEARER[1] = 'Bearer ' + replacement
        assert api(1, 'GET', path)['items'] == group['items']
        assert Core.pages == [('read', 1, 0), ('read', 1, 103)]
        try:
            Core.deny_after = 0
            api(1, 'GET', path, expected=403)
            Core.deny_after = 103
            api(1, 'GET', path, expected=403)
            api(1, 'POST', 'teaching/groups', selection, 403)
            assert len(api(1, 'GET', 'teaching/groups')) == 1
        finally:
            Core.deny_after = None
        print('Verified current teacher identity, token rotation and revocation on every roster page.')
    now = datetime.now(timezone.utc)
    end = now + timedelta(seconds=end_seconds)
    question = dict(title='hidden fixture', statement='private statement', inputDescription='in', outputDescription='out',
                    timeLimitMs=1000, memoryLimitKib=32768, points=75,
                    testCases=[dict(inputBase64='MQo=', outputBase64='Mgo=')])
    draft = dict(groupId=group['id'], title='test', notice='notice', startsAt=(now-timedelta(seconds=5)).isoformat(),
                 endsAt=end.isoformat(), attemptLimit=1, languages=['PY3'], problems=[question])
    api(2, 'POST', 'teaching/exams', draft, 403)
    paper = api(1, 'POST', 'teaching/exams', draft, 201)
    eid = paper['id']
    qid = paper['problems'][0]['id']
    admin = f'teaching/exams/{eid}'
    student = f'exams/{eid}'
    api(101, 'POST', student + '/enter', expected=403)
    if not BENCHMARK:
        try:
            Core.deny_after = 103
            api(1, 'POST', admin + '/publish', expected=403)
            assert not api(1, 'GET', 'teaching/exams')[0]['scheduled']
        finally:
            Core.deny_after = None
    api(1, 'POST', admin + '/publish')
    package = root / 'build' / 'dmoj-problems' / f'exam{qid}r1'
    assert (package / '1.in').read_bytes() == b'1\n' and (package / '1.out').read_bytes() == b'2\n'
    assert '1.in' in (package / 'init.yml').read_text()
    api(1, 'POST', admin + '/publish', expected=409)
    api(2, 'GET', admin + '/results', expected=403)
    api(101, 'GET', admin + '/gradebook', expected=403)
    api(99, 'POST', student + '/enter', expected=403)
    REVOKED.add(101)
    api(101, 'POST', student + '/enter', expected=403)
    REVOKED.clear()
    assert not api(101, 'GET', student + '/grade')['published']
    api(101, 'GET', student + '/result', expected=403)
    assert 'statement' not in str(api(101, 'GET', 'exams'))
    api(None, 'GET', f'problems/{qid}', expected=404)
    for route in ['problems', 'submissions', 'problems/recommendations']:
        assert 'private statement' not in str(api(101, 'GET', route))
    Core.calls = 0
    entered = measure('enter', STUDENTS, lambda u: api(u, 'POST', student + '/enter'))
    print('enter membership HTTP calls:', Core.calls)
    assert all('private statement' in str(row) and 'inputBase64' not in str(row) for row in entered)
    api(1, 'PUT', admin + '/release', dict(released=True), 409)
    key = str(uuid.uuid4())
    answer = dict(problemId=qid, language='PY3', sourceCode=SOURCE)
    api(101, 'POST', student + '/submissions', dict(answer, language='JAVA'), 400, key)
    if end_seconds < 60:
        time.sleep(max(0, (end - datetime.now(timezone.utc)).total_seconds() - 1.5))
    submitted = measure('submit', STUDENTS, lambda u: api(u, 'POST', student + '/submissions', answer, 201, key))
    sid = submitted[0]['id']
    assert len(set(row['id'] for row in submitted)) == COUNT
    assert 'verdict' not in str(api(101, 'GET', student + '/submissions'))
    api(101, 'GET', f'submissions/{sid}/source', expected=404)
    assert not api(101, 'GET', f'problems/{qid}/solution-versions')['items']
    api(101, 'POST', f'chat/ai-folders/0/sessions/{qid}', expected=404)
    api(101, 'POST', f'chat/ai-folders/0/sessions/{qid}/ai-turns', dict(content='fixture'), 404)
    api(101, 'POST', f'problems/{qid}/solution-versions/1/strategy-feedback', dict(allowExternalProcessing=True), 404)
    assert not api(101, 'GET', 'submissions')['items']
    assert str(qid) not in str(api(101, 'GET', 'problems/recommendations'))
    api(101, 'POST', student + '/submissions', dict(answer, sourceCode='# changed fixture'), 409, key)
    api(101, 'POST', student + '/submissions', answer, 409, str(uuid.uuid4()))
    if end_seconds >= 60:
        api(1, 'POST', admin + '/adjustments', dict(userId=101, extraMinutes=1, extraAttempts=1, reason='approved'))
        assert api(101, 'POST', student + '/enter')['exam']['attemptLimit'] == 2
        api(1, 'POST', admin + '/close', dict(reason='completed'))
        assert any(row['reason'] == 'approved' for row in api(1, 'GET', admin + '/changes'))
    else:
        time.sleep(max(0, (end - datetime.now(timezone.utc)).total_seconds() + .05))
    api(101, 'POST', student + '/enter', expected=409)
    assert api(101, 'POST', student + '/submissions', answer, 200, key)['id'] == sid
    api(1, 'PUT', admin + '/release', dict(released=True), 409)
    before = api(1, 'GET', admin + '/gradebook')
    assert all(r['score'] is None for r in before['items'])
    code = 'exam' + str(qid) + 'r1'
    grade(judge, code, COUNT)
    for _ in range(60):
        finished = api(1, 'GET', admin + '/gradebook')
        if all(item['score'] == 75 for item in finished['items']):
            break
        time.sleep(.03)
    assert len(finished['items']) == COUNT and all(r['score'] == 75 and r['attempts'] == 1 for r in finished['items'])
    assert finished['revision'] > before['revision']
    print('queue latency p50/p95 ms (includes deliberate worker delay):', sql(f"""
        SELECT percentile_disc(array[0.5,0.95]) WITHIN GROUP (ORDER BY round(1000*extract(epoch FROM
        started_at - available_at),2)) FROM exam_attempts a JOIN exam_submissions s ON s.id=a.submission_id
        WHERE s.exam_id={eid}"""))
    api(1, 'PUT', admin + '/release', dict(released=True))
    scores = measure('own grade', STUDENTS, lambda u: api(u, 'GET', student + '/result'))
    assert all(r['userId'] == u and r['score'] == 75 and len(r['submissions']) == 1
               and r['submissions'][0]['userId'] == u for u, r in zip(STUDENTS, scores))
    api(1, 'POST', admin + f'/submissions/{sid}/rejudge')
    api(101, 'GET', student + '/result', expected=403)
    revised = api(1, 'GET', admin + '/gradebook')
    assert revised['revision'] > finished['revision'] and not revised['published'] and revised['items'][0]['score'] is None
    assert api(101, 'GET', student + '/grade')['score'] is None
    grade(judge, code, 1, wrong=True)
    for _ in range(60):
        if api(1, 'GET', admin + '/gradebook')['items'][0]['score'] == 0:
            break
        time.sleep(.03)
    api(1, 'PUT', admin + '/release', dict(released=True))
    assert api(101, 'GET', student + '/grade')['score'] == 0
    assert api(102, 'GET', student + '/grade')['score'] == 75
    api(1, 'PUT', admin + '/release', dict(released=False))
    api(102, 'GET', student + '/result', expected=403)
    assert sql("""SELECT (SELECT count(*) FROM problems)+(SELECT count(*) FROM submissions)
               +(SELECT count(*) FROM submission_solution_versions)+(SELECT count(*) FROM judge_notification_outbox)""") == '0'
    if not BENCHMARK:
        check_concurrent_replay(api, draft)
        check_invitations(api, draft)
    print('Verified ownership, isolation, attempts, late grading, replay, rejudge and publication.')


def check_concurrent_replay(api, draft):
    draft = dict(draft, title='replay', languages=['PY3'], attemptLimit=1)
    paper = api(1, 'POST', 'teaching/exams', draft, 201)
    user = 101
    path = 'exams/' + str(paper['id'])
    admin = 'teaching/' + path
    api(1, 'POST', admin + '/publish')
    api(user, 'POST', path + '/enter')
    answer = dict(problemId=paper['problems'][0]['id'], language='PY3', sourceCode=SOURCE)
    key = str(uuid.uuid4())

    def replay(_):
        return api(user, 'POST', path + '/submissions', answer, (200, 201), key)

    with ThreadPoolExecutor(max_workers=12) as pool:
        rows = list(pool.map(replay, range(12)))
    assert len(set(r['id'] for r in rows)) == 1
    assert len(api(user, 'GET', path + '/submissions')) == 1
    api(1, 'POST', admin + '/adjustments', dict(userId=user, extraAttempts=1, extraMinutes=0, reason=''), 400)
    api(1, 'POST', admin + '/adjustments', dict(userId=user, extraAttempts=1, extraMinutes=0, reason='approved'))

    def race(_):
        api(user, 'POST', path + '/submissions', answer, (201, 409), str(uuid.uuid4()))

    with ThreadPoolExecutor(max_workers=12) as pool:
        list(pool.map(race, range(12)))
    assert len(api(user, 'GET', path + '/submissions')) == 2
    print('Verified same-key replay and per-person attempt cap with 12 concurrent requests.')


def check_invitations(api, draft):
    group = api(1, 'POST', 'teaching/groups', dict(groupIds=[21, 22], userIds=[101],
                      name='personal', mode='SYNC', inviteOnly=True), 201)
    invite_path = 'teaching/groups/' + str(group['id']) + '/invitations'
    accept_path = 'exams/invitations/accept'
    body = dict(userId=101, validMinutes=30)
    api(2, 'POST', invite_path, body, 403)
    api(1, 'POST', invite_path, dict(body, userId=99), 403)
    old = api(1, 'POST', invite_path, body, 201)
    issued = api(1, 'POST', invite_path, body, 201)
    credential = dict(token=issued['token'])
    api(101, 'POST', accept_path, dict(token=old['token']), 403)
    api(102, 'POST', accept_path, credential, 403)
    REVOKED.add(101)
    api(101, 'POST', accept_path, credential, 403)
    REVOKED.clear()
    paper = api(1, 'POST', 'teaching/exams', dict(draft, groupId=group['id']), 201)
    path = 'exams/' + str(paper['id'])
    admin = 'teaching/' + path
    api(1, 'POST', admin + '/publish', expected=409)
    with ThreadPoolExecutor(max_workers=8) as pool:
        joined = list(pool.map(lambda _: api(101, 'POST', accept_path, credential, (200, 409)), range(8)))
    assert sum(item.get('groupId') == group['id'] for item in joined) == 1
    api(1, 'POST', invite_path, body, 409)
    api(1, 'POST', admin + '/publish')
    late = api(1, 'POST', invite_path, dict(body, userId=102), 201)
    api(102, 'POST', accept_path, dict(token=late['token']))
    api(102, 'POST', path + '/enter', expected=403)
    api(101, 'POST', path + '/enter')
    assert [r['userId'] for r in api(1, 'GET', admin + '/gradebook')['items']] == [101]
    expired = api(1, 'POST', invite_path, dict(body, userId=103), 201)
    sql(f"""UPDATE exam_group_invitations SET issued_at=now()-interval '2 hours',
        expires_at=now()-interval '1 hour' WHERE group_id={group['id']} AND user_id=103""")
    api(103, 'POST', accept_path, dict(token=expired['token']), 409)
    print('Verified invitation ownership, revocation, reissue, one acceptance, expiry and frozen roster.')


def benchmark(port, judge, root):
    # Only the randomly named schema of this fixture is populated. 1,000 historical papers, 100 users each.
    sql("""
        INSERT INTO exam_groups (teacher_id,name,selection_id,mode)
            SELECT 1,'history','history'||n,'SNAPSHOT' FROM generate_series(1,1000) n;
        INSERT INTO exams (group_id,title,notice,starts_at,ends_at,attempt_limit,languages,total_points,scheduled_at)
            SELECT id,'fixture','old',now()-interval '2 days',now()-interval '1 day',1,
                ARRAY['PY3'],75,now()-interval '2 days' FROM exam_groups WHERE name='history';
        INSERT INTO exam_problems (exam_id,title,statement,input_description,output_description,points,time_limit_ms,memory_limit_kib)
            SELECT id,'fixture','body','in','out',75,1000,32768 FROM exams WHERE title='fixture';
        INSERT INTO exam_candidates (exam_id,user_id,entered_at)
            SELECT id,n,now()-interval '2 days' FROM exams CROSS JOIN generate_series(1001,1100) n WHERE title='fixture';
        INSERT INTO exam_submissions (exam_id,user_id,problem_id,revision,language,request_key,source_code,submitted_at)
            SELECT c.exam_id,c.user_id,q.id,1,'PY3',gen_random_uuid(),'# inert',now()-interval '2 days'
            FROM exam_candidates c JOIN exam_problems q ON q.exam_id=c.exam_id WHERE c.user_id>=1001;
        INSERT INTO exam_attempts (submission_id,attempt_no,status,verdict,finished_at)
            SELECT id,1,'FINISHED','AC',now()-interval '2 days' FROM exam_submissions WHERE user_id>=1001;
        INSERT INTO exam_candidates (exam_id,user_id)
            SELECT id,n FROM exams CROSS JOIN generate_series(101,148) n WHERE title='fixture' AND id<=13;
        ANALYZE exam_candidates;
        ANALYZE exam_submissions;
        ANALYZE exam_attempts;
        ANALYZE exams;
        ANALYZE exam_groups;
    """)
    print('list SQL plan:', sql("""
        EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)
        SELECT e.id,g.selection_id FROM exam_candidates c JOIN exams e ON e.id=c.exam_id
          JOIN exam_groups g ON g.id=e.group_id WHERE c.user_id=101 AND e.scheduled_at IS NOT NULL
          ORDER BY e.starts_at DESC,e.id DESC LIMIT 200
    """))
    count_sql = """
        SELECT coalesce(sum(calls),0) FROM public.pg_stat_statements
        WHERE query LIKE 'SELECT e.%,c.extra_minutes,c.extra_attempts,%' AND query LIKE '%ORDER BY e.starts_at%'
          AND dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
    """
    stats = sql("SELECT to_regclass('public.pg_stat_statements') IS NOT NULL") == 't'
    for _ in range(2):
        request(port, 101, 'GET', 'exams')
    prior = int(sql(count_sql)) if stats else None
    Core.calls = 0
    history = measure('list', STUDENTS, lambda u: request(port, u, 'GET', 'exams'))
    assert all(len(items) == 13 for items in history)
    print('list membership HTTP calls:', Core.calls, 'list SQL:', int(sql(count_sql))-prior if stats else 'not tracked')
    run(port, judge, root, end_seconds=5)


def start():
    jar, = [p for p in (ROOT/'build/libs').glob('SOJ-*.jar') if not p.name.endswith('-plain.jar')]
    java = str(Path(os.environ['JAVA_HOME'])/'bin/java') if os.getenv('JAVA_HOME') else 'java'
    with tempfile.TemporaryDirectory() as tmp, Server((HOST, 0), Core) as core:
        threading.Thread(target=core.serve_forever, daemon=True).start()
        with socket.socket() as s:
            s.bind((HOST, 0))
            judge = s.getsockname()[1]
        env = {k: os.environ[k] for k in ['PATH', 'SPRING_DATASOURCE_USERNAME', 'SPRING_DATASOURCE_PASSWORD']}
        env.update(SPRING_DATASOURCE_URL=os.environ['SPRING_DATASOURCE_URL'] + '?currentSchema=' + SCHEMA,
                   SERVER_PORT='0', SERVER_ADDRESS=HOST, SPRING_DOCKER_COMPOSE_ENABLED='false',
                   SBE_API_URL=f'http://{HOST}:{core.server_port}', SBE_ALLOW_LOOPBACK_HTTP='true',
                   SBE_SERVICE_ID='5', SBE_SERVICE_TOKEN=SERVICE_KEY, SOJ_JUDGE_ENABLED='true',
                   SOJ_JUDGE_KEY=WORKER_KEY, SOJ_JUDGE_PORT=str(judge))
        log = Path(tmp)/'soj.log'
        with log.open('wb') as out, subprocess.Popen([java, '-jar', str(jar)], cwd=tmp, env=env,
                                                     stdout=out, stderr=subprocess.STDOUT) as app:
            try:
                for _ in range(300):
                    match = re.search(rb'Tomcat started on port (\d+)', log.read_bytes())
                    if match:
                        break
                    if app.poll() is not None:
                        raise RuntimeError('SOJ stopped during startup')
                    time.sleep(.2)
                else:
                    raise TimeoutError('Failed to start test application')
                port = int(match[1])
                run(port, judge, Path(tmp))
                if BENCHMARK:
                    benchmark(port, judge, Path(tmp))
            except Exception:
                print('\n'.join(l[:250] for l in log.read_text().splitlines()
                                if 'Caused by:' in l or ' ERROR ' in l or ' WARN ' in l)[-1800:])
                raise
            finally:
                app.terminate()
                core.shutdown()


if __name__ == '__main__':
    sql(f'CREATE SCHEMA {SCHEMA}')
    try:
        start()
    finally:
        sql(f'DROP SCHEMA {SCHEMA} CASCADE')
