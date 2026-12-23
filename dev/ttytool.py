"""端末の対話を試すための小さな道具。python3 -I で動く。"""
import os, pty, re, select, signal, sys, time


class Tty:
    def __init__(self, argv, env):
        self.text = ''
        self.seen = 0
        self.pid, self.fd = pty.fork()
        if self.pid == 0:
            os.execvpe(argv[0], argv, env)

    def _read(self, wait):
        r, _, _ = select.select([self.fd], [], [], wait)
        if not r:
            return True
        try:
            b = os.read(self.fd, 65536)
        except OSError:
            return False
        self.text += b.decode('utf-8', 'replace').replace('\r\n', '\n')
        return bool(b)

    def expect(self, pattern, timeout=60):
        end = time.time() + timeout
        while True:
            m = re.compile(pattern).search(self.text, self.seen)
            if m:
                self.seen = m.end()
                return m
            if time.time() > end or not self._read(0.2):
                m = re.compile(pattern).search(self.text, self.seen)
                if m:
                    self.seen = m.end()
                    return m
                raise AssertionError('出てこない: %s\n----\n%s' % (pattern, self.text[-3000:]))

    def answer(self, pattern, reply, timeout=60):
        self.expect(pattern, timeout)
        time.sleep(0.05)
        os.write(self.fd, (reply + '\n').encode())

    def finish(self, timeout=60):
        end = time.time() + timeout
        while time.time() < end and self._read(0.2):
            pass
        _, status = os.waitpid(self.pid, 0)
        return os.waitstatus_to_exitcode(status)
