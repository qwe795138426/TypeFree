"""Fetch just the three pinned public unsigned artifacts. No log bodies or signed URLs."""
import datetime as dt
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess as sp
from zipfile import ZipFile

REPO = 'qwe795138426/TypeFree'
APK = 'TypeFree-standard-release-unsigned.apk'
VERSIONS = ('200', '201', '204')
PINS = json.loads(Path(__file__).with_name('pins.json').read_text())


def require(ok, stage):
    if not ok:
        raise SystemExit('HOLD: ' + stage)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def api(endpoint, limit=1024*1024, archive=False):
    # Official CLI handles GitHub's temporary artifact redirect. Do not print headers/errors.
    p = sp.run(['gh', 'api', '--hostname', 'github.com', '-X', 'GET', 'repos/' + REPO + endpoint],
               capture_output=True, timeout=120)
    require(p.returncode == 0 and 0 < len(p.stdout) <= limit, 'GitHub GET ' + endpoint)
    return p.stdout if archive else json.loads(p.stdout)


def check_origin(pin):
    art = pin['artifact']
    live = api('/actions/artifacts/' + str(art['id']))
    require({k: live[k] for k in art} == art and live['expired'] is False, 'artifact metadata')
    expires = dt.datetime.fromisoformat(live['expires_at'])
    require(expires > dt.datetime.now(dt.timezone.utc) + dt.timedelta(minutes=30), 'expiry margin')
    w = live['workflow_run']
    r = api('/actions/runs/' + str(w['id']))
    require(r['repository']['id'] == w['repository_id'] == w['head_repository_id'] == 1504386601
            and r['repository']['full_name'] == REPO and r['repository']['private'] is False
            and r['repository']['owner']['id'] == r['actor']['id'] == 40311028
            and r['id'] == w['id'] and r['head_sha'] == w['head_sha'] and r['head_branch'] == w['head_branch']
            and r['run_attempt'] == 1 and r['workflow_id'] == 474323693 and r['event'] == 'push'
            and r['status'] == 'completed' and r['conclusion'] == 'success', 'run owner/head/attempt')


def unpack(v, pin, blob, tools):
    art = pin['artifact']
    require(len(blob) == art['size_in_bytes'] and 'sha256:' + sha(blob) == art['digest'], 'archive digest')
    with ZipFile(io.BytesIO(blob)) as z:
        require(sorted(z.namelist()) == sorted(['receipt.txt', 'SHA256SUMS', APK]), 'archive members')
        receipt, data = z.read('receipt.txt'), z.read(APK)
        require(sha(receipt) == pin['receipt_sha256'] and len(data) == pin['apk_bytes']
                and sha(data) == pin['apk_sha256'] and z.read('SHA256SUMS') == f'{sha(data)}  {APK}\n'.encode(),
                'raw receipt/APK')
    meta = dict(line.split('=', 1) for line in receipt.decode().splitlines())
    w = art['workflow_run']
    require(meta['run'] == str(w['id']) + '/1' and meta['workflow'] == w['head_sha']
            and meta['product'] == pin['validation'] and meta['tree'] == pin['tree']
            and meta['source'] == pin['product'] and meta['signed'] == 'false'
            and meta['variant'] == 'standardRelease' and meta['trial'] == 'true', 'receipt binding')
    # 200 predates the versionCode receipt field. Require actual manifest version for all three.
    with ZipFile(io.BytesIO(data)) as z:
        require(re.findall(rb'revision: "([0-9a-f]{40})"', z.read('META-INF/version-control-info.textproto'))
                == [pin['validation'].encode()], 'APK VCS')
        require([n for n in z.namelist() if n.endswith('.dex')] == ['classes.dex'], 'DEX count')
        dex = sha(z.read('classes.dex'))
        require(dex == pin['dex_sha256'], 'DEX SHA256')
    path = Path(os.environ['RUNNER_TEMP']) / (v + '.apk')
    with path.open('xb') as f:
        f.write(data)
    path.chmod(0o400)
    badge = sp.check_output([tools / 'aapt2', 'dump', 'badging', path], timeout=20).decode().splitlines()[0]
    require(badge.startswith(f"package: name='com.typefree.ime' versionCode='{v}' versionName='4.1.1' "), 'manifest')
    print(f'vc={v} artifact={art["id"]} run={w["id"]}/1 C={w["head_sha"]} V={meta["product"]} '
          f'zip={sha(blob)} receipt={sha(receipt)} apk={sha(data)} dex={dex}', flush=True)
    return path


def boundary(v, path, tools):
    # Print actual dexdump instructions, scoped to the pinned coroutine, never an app log.
    cls, method_name, pc, registers = {'200': ('jb', 's', '16e0', '263'), '201': ('kb', 's', '183f', '353'),
                          '204': ('mb', 'v', '167e', '351')}[v]
    descriptor = f'LC3/{cls};'
    target = ('.commitResolvedOutput:(Ljava/lang/String;Ljava/lang/String;JLcom/typefree/ime/data/VoiceIntentMode;)Z'
              if v == '204' else '.k:(Ljava/lang/String;Ljava/lang/String;JZ)Z')
    hits = []
    inside = method = False
    with sp.Popen([tools / 'dexdump', '-d', path], stdout=sp.PIPE) as proc:
        for raw in proc.stdout:
            if raw.startswith(b'  Class descriptor'):
                inside = raw.split()[-1] == ("'" + descriptor + "'").encode()
                method = False
            if not inside:
                continue
            if raw.startswith(b'      name '):
                method = raw.split()[-1] == ("'" + method_name + "'").encode()
            if method and raw.startswith(b'      registers '):
                require(raw.split()[-1] == registers.encode(), 'coroutine registers')
            if method and ('|' + pc + ': invoke-').encode() in raw:
                hits.append(raw.decode().split('|', 1)[1].strip())
        require(proc.wait() == 0, 'dexdump')
    require(len(hits) == 1 and descriptor + target in hits[0] and '/range ' in hits[0], 'actual DEX call')
    print('vc=' + v, descriptor + '.' + method_name, hits[0], flush=True)


if __name__ == '__main__':
    require(tuple(PINS) == VERSIONS, 'controls')
    tools = Path(os.environ['ANDROID_HOME']) / 'build-tools/37.0.0'
    for v in VERSIONS:
        check_origin(PINS[v])
    for v in VERSIONS:
        art = PINS[v]['artifact']
        blob = api('/actions/artifacts/' + str(art['id']) + '/zip', art['size_in_bytes'], True)
        boundary(v, unpack(v, PINS[v], blob, tools), tools)
