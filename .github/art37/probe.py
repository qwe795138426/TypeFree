"""Offline only. One fresh app_process per sample, no install or app lifecycle."""
import os
from pathlib import Path
import subprocess as sp
import time
from fetch import PINS, VERSIONS, require, sha

SERIAL = 'emulator-5582'
FINGERPRINT = 'google/sdk_gphone64_x86_64/emu64xa:17/CE4A.260930.018/17096306:userdebug/dev-keys'
SERVICE = 'com.typefree.ime.ime.TypeFreeInputMethodService'


def adb(*args, timeout=30):
    return sp.run(['adb', '-s', SERIAL, *args], capture_output=True, text=True, timeout=timeout)


def shell(command):
    r = adb('shell', '-T', command)
    require(r.returncode == 0 and not r.stderr, 'guest command')
    return r.stdout.strip()


def stage(path, name, digest):
    dest = '/data/local/tmp/' + name
    require(sha(path.read_bytes()) == digest, 'host digest')
    require(adb('push', '-q', str(path), dest, timeout=60).returncode == 0, 'adb push')
    shell('chmod 444 ' + dest)
    require(shell('sha256sum ' + dest).split() == [digest, dest], 'guest digest')
    return dest


def validate(v, r):
    require(v in VERSIONS and not r.stderr, 'unexpected version or stderr')
    lines = r.stdout.splitlines()
    if v != '201':
        require(r.returncode == 0 and lines == ['RESULT=CONSTRUCTED ' + SERVICE], 'construction ' + v)
        return
    require(r.returncode == 1 and len(lines) == 9 and lines[:2] == [
        'RESULT=FAILED java.lang.VerifyError', 'java.lang.VerifyError'], 'negative class/exit')
    msg = lines[2]
    require(msg.startswith('Verifier rejected class C3.kb: java.lang.Object C3.kb.s(')
            and ' failed to verify: java.lang.Object C3.kb.s(' in msg
            and msg.endswith(': [0x183F] register v343 has type Reference java.lang.Object but expected Boolean '
                             "(declaration of 'C3.kb' appears in /data/local/tmp/" + PINS[v]['apk_sha256'] + '.apk)')
            and lines[3:] == [SERVICE + '.<init>(SourceFile:409)',
                              'java.lang.Class.newInstance(Native Method)',
                              'android.app.AppComponentFactory.instantiateService(AppComponentFactory.java:134)',
                              'Probe.main(Probe.java:12)',
                              'com.android.internal.os.RuntimeInit.nativeFinishInit(Native Method)',
                              'com.android.internal.os.RuntimeInit.main(RuntimeInit.java:367)'], 'negative PC/type/stack')


def run():
    require(tuple(PINS) == VERSIONS and os.geteuid() != 0, 'control set / uid')
    deadline = time.monotonic() + 300
    while True:
        os.kill(int(os.environ['EMU_PID']), 0)
        require(time.monotonic() < deadline, 'boot timeout')
        if sp.check_output(['adb', 'devices'], text=True, timeout=10).splitlines()[1:2] == [SERIAL + '\tdevice']:
            if shell('getprop sys.boot_completed') == '1':
                break
        time.sleep(2)
    require(sp.check_output(['adb', 'devices'], text=True, timeout=10).strip().splitlines()[1:]
            == [SERIAL + '\tdevice'], 'unexpected device')
    actual = [shell('getprop ' + p) for p in ('ro.build.version.sdk', 'ro.product.cpu.abi', 'ro.build.fingerprint')]
    require(actual == ['37', 'x86_64', FINGERPRINT], 'API/ABI/image')
    shell('cmd connectivity airplane-mode enable && svc wifi disable && svc data disable')
    require(shell('settings get global airplane_mode_on') == '1', 'airplane mode')
    require(not shell('pm list packages com.typefree.ime'), 'unexpected installed package')
    print('Cold boot:', *actual, flush=True)
    root = Path(os.environ['RUNNER_TEMP'])
    probe = root / 'dex/classes.dex'
    digest = sha(probe.read_bytes())
    guest_probe = stage(probe, 'probe.dex', digest)
    print('guest probe SHA256', digest, flush=True)
    passed = []
    for v in VERSIONS:
        h = PINS[v]['apk_sha256']
        apk = stage(root / (v + '.apk'), h + '.apk', h)
        for sample in (1, 2):
            r = adb('shell', '-T', f'CLASSPATH={guest_probe}:{apk} app_process /system/bin Probe', timeout=45)
            print('vc', v, 'sample', sample, 'guest SHA256', h, 'exit', r.returncode,
                  'stdout SHA256', sha(r.stdout.encode()), flush=True)
            validate(v, r)
            # Only validated constructor / verifier output, never logcat, boot logs or arbitrary errors.
            print(r.stdout, end='', flush=True)
            passed.append(v)
    require(passed == ['200', '200', '201', '201', '202', '202'], 'incomplete')
    print('ART37_GATE_PASS', os.environ['GITHUB_RUN_ID'], os.environ['GITHUB_SHA'], *passed)


if __name__ == '__main__':
    run()
