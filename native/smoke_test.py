#!/usr/bin/env python3
"""Run the real socket/control loop without access to device settings or sysfs."""
import contextlib
import os
from pathlib import Path
import secrets
import select
import signal
import socket
import subprocess
import sys
import tempfile
import time
import unittest

SOURCE = Path(__file__).resolve().parent / 'src'
IDLE_FIXTURE_MS = 1500
SETTINGS = '''#!{python}
import os, sys, time
from pathlib import Path
p = Path.cwd()
assert p.parent == Path(__file__).resolve().parent and p.name.startswith('case-')
a = sys.argv[1:]
if a[:1] == ['settings']:
    a = a[1:]
state = p/'system_owner'
if a == ['get', 'system', 'cooling_fan_enable']:
    print(state.read_text())
    sys.exit(0)
assert a[:3] == ['put','system','cooling_fan_enable'] and len(a) == 4 and a[3] in ('0','1'), a
with (p/'settings_log').open('a') as f:
    f.write(a[3]+'\\n')
reject = p/'reject'
if reject.exists() and reject.read_text() == a[3]:
    sys.exit(1)
pretend = p/'pretend_ok'
if pretend.exists() and pretend.read_text() == a[3]:
    sys.exit(0)
phase = 'release' if a[3] == '1' else 'takeover'
if (p/('hold_'+phase)).exists():
    (p/(phase+'_entered')).touch()
    end = time.monotonic()+5
    while not (p/(phase+'_allowed')).exists():
        if time.monotonic() > end:
            sys.exit(1)
        time.sleep(.01)
tmp = p/('setting-'+str(os.getpid()))
tmp.write_text(a[3])
tmp.replace(state)
'''


def until(probe, seconds=5):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        result = probe()
        if result:
            return result
        time.sleep(.02)
    raise AssertionError('condition timed out')


class Client:
    def __init__(self, name):
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(5)
        try:
            self.sock.connect('\0' + name)
        except BaseException:
            self.sock.close()
            raise
        self.lines = self.sock.makefile('r', encoding='ascii')

    def __enter__(self):
        return self

    def __exit__(self, *unused):
        self.lines.close()
        self.sock.close()

    def send(self, text):
        self.sock.sendall((text + '\n').encode('ascii'))

    def reply(self):
        head = self.lines.readline(4096).rstrip('\n')
        if not head:
            raise ConnectionError('missing reply')
        if head.startswith('OK count='):
            count = int(head.partition('=')[2]); assert 0 <= count <= 7200
            lines = [self.lines.readline(4096).rstrip('\n') for _ in range(count)]
            assert all(lines), lines
            return lines
        return head

    def cmd(self, text):
        self.send(text)
        return self.reply()


def kv(line):
    assert line.startswith('OK '), line
    return dict(field.split('=', 1) for field in line.split() if '=' in field)


class Smoke(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if os.getuid() == 0:
            raise RuntimeError('never run a device-facing fixture as root')
        tmp = tempfile.TemporaryDirectory(prefix='fanctld-smoke-')
        cls.addClassCleanup(tmp.cleanup)
        cls.root = Path(tmp.name).resolve()
        settings = cls.root/'settings_fixture'
        settings.write_text(SETTINGS.format(python=Path(sys.executable).resolve()))
        settings.chmod(0o700)
        thermal = cls.root/'thermal/thermal_zone0'
        thermal.mkdir(parents=True)
        (thermal/'type').write_text('cpu-fixture\n')
        (thermal/'temp').write_text('45000\n')
        platform = cls.root/'no_devices'
        platform.mkdir()
        # Compile a disposable copy: --fan-path alone does not fence Android Settings.
        copy = cls.root/'src'
        copy.mkdir()
        ns = 0
        nf = 0
        for path in SOURCE.glob('*.rs'):
            text = path.read_text()
            ns += text.count('/system/bin/settings') + text.count('/system/bin/cmd')
            nf += text.count('IDLE_RELEASE_MS: u128 = 300_000;')
            for original, replacement in (
                ('/system/bin/settings', str(settings)),
                ('/system/bin/cmd', str(settings)),
                ('/sys/class/thermal', str(thermal.parent)),
                ('/sys/devices/platform', str(platform)),
                ('IDLE_RELEASE_MS: u128 = 300_000;', f'IDLE_RELEASE_MS: u128 = {IDLE_FIXTURE_MS};'),
            ):
                text = text.replace(original, replacement)
            assert '/system/bin/' not in text and '/sys/' not in text, path
            (copy/path.name).write_text(text)
        assert ns in (1, 2) and nf == 1, (ns, nf)
        cls.bin = cls.root/'fanctld-fixture'
        subprocess.run(['rustc', '--edition=2021', str(copy/'main.rs'), '-o', str(cls.bin)], check=True, timeout=60)

    @contextlib.contextmanager
    def daemon(self, *, supervisor=False, build=None):
        d = Path(tempfile.mkdtemp(prefix='case-', dir=self.root))
        (d/'system_owner').write_text('1')
        (d/'pwm').write_text('7\n')
        (d/'settings_log').touch()
        name = 'fanctld-smoke-' + secrets.token_hex(12)
        args = [str(self.bin), '--name', name, '--mode', 'system', '--interval', '500',
                '--fan-path', str(d/'pwm'), '--app-uid', str(os.getuid())]
        if supervisor:
            args += ['--supervise']
        if build:
            args += ['--build-id', build]
        with (d/'daemon.log').open('w') as log:
            p = subprocess.Popen(args, cwd=d, stdin=subprocess.DEVNULL, stdout=log,
                                 stderr=subprocess.STDOUT, start_new_session=True)
            try:
                def connect():
                    if p.poll() is not None:
                        self.fail((d/'daemon.log').read_text())
                    try:
                        return Client(name)
                    except ConnectionRefusedError:
                        return None
                with until(connect) as c:
                    yield d, name, c, p
            finally:
                (d/'release_allowed').touch()
                (d/'takeover_allowed').touch()
                if p.poll() is None:
                    os.killpg(p.pid, signal.SIGKILL)
                    p.wait(timeout=4)
                with self.assertRaises(ConnectionRefusedError):
                    Client(name)

    def test_takeover_refused_is_not_success_and_never_writes_pwm(self):
        with self.daemon() as (d, _, c, p):
            self.assertEqual(c.cmd('PWM 42'), 'OK pwm=42')
            (d/'reject').write_text('0')
            reply = c.cmd('MODE manual')
            # A real rejected write, not a test of early parsing failure.
            self.assertIn('0', (d/'settings_log').read_text().splitlines())
            self.assertEqual(reply, 'ERR handover_takeover')
            self.assertEqual(kv(c.cmd('STATUS'))['mode'], 'system')
            self.assertEqual((d/'system_owner').read_text(), '1')
            self.assertEqual((d/'pwm').read_text().strip(), '7')
            self.assertEqual(c.cmd('STOP'), 'OK stop')
            self.assertEqual(p.wait(timeout=4), 0)

    def test_idle_failed_release_and_stop_retry_without_exiting(self):
        with self.daemon() as (d, _, c, p):
            self.assertEqual(c.cmd('MODE manual'), 'OK mode=manual')
            self.assertEqual((d/'system_owner').read_text(), '0')
            (d/'reject').write_text('1')
            until(lambda: '1' in (d/'settings_log').read_text().splitlines())
            self.assertEqual(c.cmd('STOP'), 'ERR handover_release')
            self.assertIsNone(p.poll())
            self.assertEqual((d/'system_owner').read_text(), '0')
            self.assertEqual(kv(c.cmd('STATUS'))['owner'], 'release_pending')
            (d/'reject').unlink()
            until(lambda: (d/'system_owner').read_text() == '1')
            self.assertEqual(c.cmd('STOP'), 'OK stop')
            self.assertEqual(p.wait(timeout=4), 0)

    def test_success_exit_with_wrong_settings_readback_is_refused(self):
        with self.daemon() as (d, _, c, p):
            (d/'pretend_ok').write_text('0')
            self.assertEqual(c.cmd('MODE manual 37'), 'ERR handover_takeover')
            self.assertEqual((d/'settings_log').read_text().splitlines(), ['0'])
            self.assertEqual((d/'system_owner').read_text(), '1')
            self.assertEqual((d/'pwm').read_text().strip(), '7')
            self.assertEqual(c.cmd('STOP'), 'OK stop')
            self.assertEqual(p.wait(timeout=4), 0)

    def test_concurrent_release_then_takeover_cannot_overtake(self):
        with self.daemon() as (d, name, c, p), Client(name) as other:
            self.assertEqual(c.cmd('MODE manual'), 'OK mode=manual')
            (d/'hold_release').touch()
            c.send('MODE system')
            until(lambda: (d/'release_entered').exists())
            other.send('MODE manual')
            early = bool(select.select([other.sock], [], [], .4)[0])
            (d/'release_allowed').touch()
            self.assertEqual(c.reply(), 'OK mode=system')
            self.assertEqual(other.reply(), 'OK mode=manual')
            self.assertFalse(early, 'new request completed while an earlier release was blocked')
            self.assertEqual((d/'system_owner').read_text(), '0')
            self.assertEqual(kv(c.cmd('STATUS'))['mode'], 'manual')
            self.assertEqual(c.cmd('STOP'), 'OK stop')
            self.assertEqual(p.wait(timeout=4), 0)

    def test_external_pwm_readback_and_manual_value(self):
        with self.daemon() as (d, _, c, p):
            pwm = d/'pwm'
            pwm.write_text('20\n')
            until(lambda: kv(c.cmd('STATUS')).get('pwm') == '20', seconds=2)
            self.assertEqual(c.cmd('MODE manual 42'), 'OK mode=manual')
            until(lambda: pwm.read_text().strip() == '42')
            self.assertEqual(kv(c.cmd('STATUS'))['target'], '42')
            other = d/'external_pwm'
            other.write_text('27\n')
            other.replace(pwm)
            until(lambda: pwm.read_text().strip() == '42', seconds=2)
            self.assertEqual(c.cmd('MODE system'), 'OK mode=system')
            pwm.unlink()
            until(lambda: kv(c.cmd('STATUS')).get('pv') == '0', seconds=2)
            self.assertEqual(kv(c.cmd('STATUS'))['pwm'], '-1')
            self.assertEqual(c.cmd('STOP'), 'OK stop')
            self.assertEqual(p.wait(timeout=4), 0)

    def test_readers_do_not_extend_control_and_same_daemon_reconnects(self):
        # Keep polling STATUS. Read-only clients must not keep the control lease alive.
        with self.daemon(build='e'*64) as (d, name, c, p), Client(name) as reader:
            self.assertEqual(c.cmd('MODE manual'), 'OK mode=manual')
            self.assertEqual((d/'system_owner').read_text(), '0')
            def released():
                return kv(reader.cmd('STATUS'))['mode'] == 'system' and (d/'system_owner').read_text() == '1'
            until(released, seconds=3)
            self.assertIsNone(p.poll())
            with Client(name) as new:
                version = kv(new.cmd('VERSION'))
                self.assertEqual(version.get('proto'), '4')
                self.assertEqual(version.get('build'), 'e'*64)
                ev = new.cmd('EVENTS 16')
                self.assertEqual(sum('ev=start ' in line for line in ev), 1)
                self.assertTrue(any('ev=idle_release ' in line for line in ev))
                self.assertEqual(new.cmd('STOP'), 'OK stop')
            self.assertEqual(p.wait(timeout=4), 0)

    def test_guardian_restores_after_worker_death(self):
        with self.daemon(supervisor=True) as (d, _, c, p):
            self.assertEqual(c.cmd('MODE manual'), 'OK mode=manual')
            self.assertEqual((d/'system_owner').read_text(), '0')
            worker = int(kv(c.cmd('VERSION'))['pid'])
            self.assertNotEqual(worker, p.pid)
            s = Path(f'/proc/{worker}/stat').read_text().rsplit(')', 1)[1].split()
            self.assertEqual(int(s[1]), p.pid)
            self.assertEqual(Path(f'/proc/{worker}/exe').resolve(strict=True), self.bin)
            # This PID is the verified direct child of our still-live fixture guardian.
            os.kill(worker, signal.SIGKILL)
            until(lambda: (d/'system_owner').read_text() == '1')
            self.assertNotEqual(p.wait(timeout=4), 0)
            self.assertFalse(Path(f'/proc/{worker}').exists())

    def test_guardian_awaits_pending_write_then_restores_after_worker_death(self):
        with self.daemon(supervisor=True) as (d, name, c, p), Client(name) as observer:
            worker = int(kv(c.cmd('VERSION'))['pid'])
            self.assertNotEqual(worker, p.pid)
            proc_stat = Path(f'/proc/{worker}/stat').read_text().rsplit(')', 1)[1].split()
            self.assertEqual(int(proc_stat[1]), p.pid)
            self.assertEqual(Path(f'/proc/{worker}/exe').resolve(strict=True), self.bin)
            (d/'hold_takeover').touch()
            c.send('MODE manual 37')
            until(lambda: (d/'takeover_entered').exists())
            self.assertEqual(kv(observer.cmd('STATUS'))['owner'], 'taking_over')
            os.kill(worker, signal.SIGKILL)
            (d/'takeover_allowed').touch()
            self.assertNotEqual(p.wait(timeout=4), 0)
            self.assertEqual((d/'settings_log').read_text().splitlines(), ['0', '1'])
            self.assertEqual((d/'system_owner').read_text(), '1')
            self.assertEqual((d/'pwm').read_text().strip(), '7')


if __name__ == '__main__':
    unittest.main(verbosity=2)
