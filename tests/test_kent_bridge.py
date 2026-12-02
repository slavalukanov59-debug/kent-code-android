#!/usr/bin/env python3
"""Linux integration test for the Termux loopback helper."""
import hmac
import hashlib
from io import BytesIO
import json
from pathlib import Path
import secrets
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time
import zipfile
import uuid

HELLO = b"KENT-BRIDGE-2"
ADDRESS = ("127.0.0.1", 47883)
BASE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BASE))
sys.dont_write_bytecode = True
from tools.kent_bridge_server import developer_command


def signature(key, label, client_nonce, server_nonce, payload=b""):
    return hmac.digest(key, HELLO + b"\0" + label + b"\0" + client_nonce + server_nonce + payload, "sha256")


def read_exact(sock, size):
    result = bytearray()
    while len(result) < size:
        chunk = sock.recv(size - len(result))
        if not chunk:
            raise AssertionError("Incomplete response")
        result.extend(chunk)
    return bytes(result)


def read_frame(sock):
    length = struct.unpack("!I", read_exact(sock, 4))[0]
    assert 1 <= length <= 24000
    return read_exact(sock, length)


def write_frame(sock, contents):
    data = struct.pack("!I", len(contents)) + contents
    sock.sendall(data[:2])
    sock.sendall(data[2:])


def challenge(sock, key):
    client_nonce = secrets.token_bytes(32)
    write_frame(sock, HELLO + client_nonce)
    challenge_frame = read_frame(sock)
    assert len(challenge_frame) == 64
    server_nonce, server_mac = challenge_frame[:32], challenge_frame[32:]
    legit = hmac.compare_digest(server_mac, signature(key, b"server", client_nonce, server_nonce))
    return client_nonce, server_nonce, legit


def ask(key, command, work_dir=".", mode="termux", timeout=10):
    payload = json.dumps(dict(mode=mode, command=command, workDir=work_dir, timeout=timeout)).encode()
    with socket.create_connection(ADDRESS, timeout=5) as sock:
        client_nonce, server_nonce, legit = challenge(sock, key)
        assert legit
        request = signature(key, b"request", client_nonce, server_nonce, payload) + payload
        write_frame(sock, request)
        response = read_frame(sock)
        result = response[32:]
        assert hmac.compare_digest(response[:32], signature(key, b"response", client_nonce, server_nonce, result))
    return json.loads(result), request


def read_signed(sock, key, client_nonce, server_nonce):
    frame = read_frame(sock)
    assert hmac.compare_digest(frame[:32], signature(key, b"response", client_nonce, server_nonce, frame[32:]))
    return json.loads(frame[32:])


def health(key, **fields):
    return query(key, dict(mode="health", **fields))


def query(key, fields):
    payload = json.dumps(fields).encode()
    with socket.create_connection(ADDRESS, timeout=5) as sock:
        client_nonce, server_nonce, legit = challenge(sock, key)
        assert legit
        write_frame(sock, signature(key, b"request", client_nonce, server_nonce, payload) + payload)
        return read_signed(sock, key, client_nonce, server_nonce)


def snapshot(files):
    data = BytesIO()
    with zipfile.ZipFile(data, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for name, content in files:
            archive.writestr(name, content)
    return data.getvalue()


def developer_request(sock, key, program, check, inputs, archive=None, *, digest=None, timeout=10, argv=None, execution_id=None, issued=None, outputs=None):
    client_nonce, server_nonce, legit = challenge(sock, key)
    assert legit
    if argv is None:
        try:
            args, _, _ = developer_command(program, check, inputs)
            argv = [program, *args]
        except ValueError:
            argv = []
    request = dict(mode="developer", program=program, check=check, inputs=inputs, argv=argv, workDir=".", timeout=timeout)
    if execution_id is not None:
        request.update(mode="developer_v2", executionId=execution_id, issuedAt=issued, outputs=outputs or [])
    if archive is not None:
        request.update(archiveBytes=len(archive), archiveSha256=digest or hashlib.sha256(archive).hexdigest())
    payload = json.dumps(request).encode()
    write_frame(sock, signature(key, b"request", client_nonce, server_nonce, payload) + payload)
    if archive is not None:
        response = read_signed(sock, key, client_nonce, server_nonce)
        if response.get("status") != "ready":
            return response, None
        sock.sendall(archive)
    return None, (client_nonce, server_nonce)


def developer(key, program, check, inputs, archive=None, **options):
    with socket.create_connection(ADDRESS, timeout=6) as sock:
        response, challenge_data = developer_request(sock, key, program, check, inputs, archive, **options)
        if response is None:
            response = read_signed(sock, key, *challenge_data)
        return response


with tempfile.TemporaryDirectory() as tmp:
    home = Path(tmp)
    start = ("import sys; from pathlib import Path; from tools.kent_bridge_server import main; "
             "sys.exit(main(Path(sys.argv[1]), sys.argv[2]))")
    server = subprocess.Popen([sys.executable, "-u", "-B", "-c", start, tmp, shutil.which("bash")],
                              cwd=BASE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    try:
        token_file = home / ".kent-bridge" / "token"
        for _ in range(60):
            if token_file.exists():
                try:
                    with socket.create_connection(ADDRESS, timeout=0.2):
                        break
                except OSError:
                    pass
            time.sleep(0.1)
        else:
            raise AssertionError("Server failed to listen")
        token = token_file.read_bytes().strip()
        assert len(token) == 48
        assert (token_file.stat().st_mode & 0o777) == 0o600

        marker = home / "approved-run"
        assert health(token, healthVersion=1) == dict(status="healthy", healthVersion=1)
        for unsupported in (True, 2, "1"):
            assert health(token, healthVersion=unsupported)["status"] == "rejected"
        unexpected = health(token, healthVersion=1, command="touch approved-run", workDir=".", timeout=5)
        assert unexpected["status"] == "rejected" and not marker.exists(), unexpected
        assert not list((home / ".kent-bridge").glob("check-*"))

        duplicate_home = home / "other-home"
        duplicate_home.mkdir()
        duplicate = subprocess.run([sys.executable, "-u", "-B", "-c", start, str(duplicate_home), shutil.which("bash")],
                                   cwd=BASE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=5)
        assert duplicate.returncode == 0 and not duplicate.stderr, duplicate
        assert token not in duplicate.stdout and not list(duplicate_home.iterdir())
        assert health(token, healthVersion=1)["status"] == "healthy"

        # Sending a previously used signed command with a fresh challenge must fail.
        success, signed_request = ask(token, "touch approved-run && printf 'КЕНТ_OK,%s' \"a'b\"")
        assert success == dict(status="exited", exitCode=0, detached=False, output="КЕНТ_OK,a'b"), success
        assert marker.exists()
        marker.unlink()
        with socket.create_connection(ADDRESS, timeout=5) as sock:
            assert challenge(sock, token)[2]
            write_frame(sock, signed_request)
            assert sock.recv(1) == b""
        assert not marker.exists()
        with socket.create_connection(ADDRESS, timeout=5) as sock:
            assert not challenge(sock, b"x" * 48)[2]
        with socket.create_connection(ADDRESS, timeout=5) as sock:
            legacy = json.dumps(dict(token=token.decode(), mode="termux", command="touch approved-run")).encode()
            write_frame(sock, legacy)
            try:
                assert sock.recv(1) == b""
            except ConnectionResetError:
                pass
        assert not marker.exists()

        workspace = home / "project's dir"
        workspace.mkdir()
        result, _ = ask(token, 'printf "%s" "$PWD"', workspace.name)
        assert result["output"] == str(workspace), result
        (home / "outside").symlink_to(BASE, target_is_directory=True)
        for invalid in ("../", "outside", "/etc", "./nested"):
            result, _ = ask(token, "printf ESCAPED", invalid)
            assert result["status"] == "rejected", result
        result, _ = ask(token, "id", workspace.name, mode="adb")
        assert result["status"] == "rejected", result
        result, _ = ask(token, "id", mode="adb")
        assert result["status"] == "rejected" and "rish" in result["message"], result

        result, _ = ask(token, "printf 'ERROR'; exit 7")
        assert result["exitCode"] == 7 and result["output"] == "ERROR", result
        result, _ = ask(token, "python3 -c 'import sys; sys.stdout.buffer.write(bytes([1]) * 60000)'")
        assert result["status"] == "exited" and result["output"].startswith("\x01" * 100), result
        assert result["output"].endswith("[Вывод сокращён]"), result

        result = developer(token, "python3", "version", [])
        assert result["status"] == "exited" and result["exitCode"] == 0 and "Python " in result["stdout"], result
        result = developer(token, "bash", "version", [])
        assert result["status"] == "rejected", result
        result = developer(token, "python3", "version", [], argv=["python3", "-c", "print('altered')"])
        assert result["status"] == "rejected", result
        result = developer(token, "python3", "syntax", ["../outside.py"])
        assert result["status"] == "rejected", result
        result = developer(token, "python3", "syntax", ["-c.py"])
        assert result["status"] == "rejected", result
        result = developer(token, "python3", "syntax", ["broken.py"], snapshot([("broken.py", "def invalid(")]))
        assert result["exitCode"] != 0 and "SyntaxError" in result["stderr"] and not result["stdout"], result
        valid = snapshot([("nested/hello.py", "print('syntax only')")])
        result = developer(token, "python3", "syntax", ["nested/hello.py"], valid)
        assert result["exitCode"] == 0 and "syntax only" not in result["stdout"], result
        result = developer(token, "python3", "tests", [], valid)
        assert result["exitCode"] == 4 and "No tests discovered" in result["stderr"], result
        result = developer(token, "python3", "syntax", ["nested/hello.py"], valid, digest="0" * 64)
        assert result["status"] == "rejected" and "сумма" in result["message"], result
        file_escape = snapshot([("../approved-run", b"escaped")])
        result = developer(token, "python3", "syntax", ["inside.py"], file_escape)
        assert result["status"] == "rejected" and not marker.exists(), result
        link = zipfile.ZipInfo("unsafe.py")
        link.create_system = 3
        link.external_attr = 0o120777 << 16
        result = developer(token, "python3", "syntax", ["unsafe.py"], snapshot([(link, "/etc/passwd")]))
        assert result["status"] == "rejected", result
        if shutil.which("c++"):
            code = """
            #include <cmath>
            int main() {
                double a = 1, b = -3, c = 2;
                double root = (-b + std::sqrt(b*b - 4*a*c)) / (2*a);
                return root == 2 ? 0 : 1;
            }
            """
            result = developer(token, "c++", "compile", ["main with spaces.cpp"],
                               snapshot([("main with spaces.cpp", code)]))
            assert result["status"] == "exited" and result["exitCode"] == 0, result

        started = home / "check-started"
        late = home / "check-child-escaped"
        late_code = f"import time; from pathlib import Path; time.sleep(2); Path({str(late)!r}).touch()"
        test_code = f"""
import subprocess
import sys
import time
import unittest
from pathlib import Path

class CancellationTest(unittest.TestCase):
    def test_wait(self):
        subprocess.Popen([sys.executable, "-I", "-c", {late_code!r}])
        Path({str(started)!r}).touch()
        print("ready", flush=True)
        time.sleep(30)
"""
        with socket.create_connection(ADDRESS, timeout=6) as sock:
            initial, nonces = developer_request(sock, token, "python3", "tests", [],
                                                snapshot([("test_cancel.py", test_code)]))
            assert initial is None
            for _ in range(30):
                if started.exists():
                    break
                time.sleep(0.05)
            assert started.exists(), "The test command never started"
            assert health(token, healthVersion=1)["status"] == "healthy"
            write_frame(sock, signature(token, b"cancel", *nonces))
            result = read_signed(sock, token, *nonces)
            assert result["status"] == "cancelled" and result["exitCode"] is not None and not result["detached"], result

        info = query(token, {"mode": "capabilities"})
        assert info["protocolVersion"] == 2 and info["freeBytes"] > 0 and "python3" in info["executables"]
        assert info["os"] and info["arch"] and info["isolation"] == "same Termux UID"
        execution = str(uuid.uuid4())
        issued = int(time.time())
        count = home / "receipt-count"
        fixture = ("import unittest\nfrom pathlib import Path\nclass Run(unittest.TestCase):\n"
                   "    def test_once(self):\n"
                   f"        with Path({str(count)!r}).open('a') as log: log.write('1')\n")
        archive = snapshot([("test_once.py", fixture)])
        first = developer(token, "python3", "tests", [], archive, execution_id=execution, issued=issued)
        assert first["exitCode"] == 0 and first["executionId"] == execution and count.read_text() == "1", first
        assert first["archiveSha256"] == hashlib.sha256(archive).hexdigest()
        assert query(token, dict(mode="job", action="status", executionId=execution)) == first
        replay = developer(token, "python3", "tests", [], archive, execution_id=execution, issued=issued)
        assert replay == first and count.read_text() == "1", replay
        mismatch = developer(token, "python3", "version", [], execution_id=execution, issued=issued)
        assert mismatch["status"] == "rejected" and count.read_text() == "1"
        stale = developer(token, "python3", "version", [], execution_id=str(uuid.uuid4()), issued=issued-400)
        assert stale["status"] == "rejected"
        # Request only named outputs; the originals stay in the app-side snapshot.
        artifact_code = """import unittest, zipfile
from pathlib import Path
class Emit(unittest.TestCase):
    def test_build(self):
        Path('changed.txt').write_text('after\\n')
        Path('generated.log').write_text('ok')
        Path('bad.jar').write_text('plain text')
        with zipfile.ZipFile('out.jar','w') as archive:
            archive.writestr('META-INF/MANIFEST.MF','Manifest-Version: 1.0')
"""
        outputs_id = str(uuid.uuid4())
        outputs = ["changed.txt", "generated.log", "out.jar", "bad.jar"]
        captured = developer(token, "python3", "tests", [], snapshot([("test_emit.py", artifact_code), ("changed.txt", "before\n")]),
                             execution_id=outputs_id, issued=issued, outputs=outputs)
        assert captured["exitCode"] == 0, captured
        inspect = dict(mode="outputs", executionId=outputs_id)
        listing = query(token, inspect)
        assert listing["archiveSha256"] == captured["archiveSha256"]
        files = {f["path"]: f for f in listing["files"]}
        assert set(files) == {"changed.txt","generated.log","out.jar"} and listing["notes"], listing
        assert files["changed.txt"]["expected_sha256"] == hashlib.sha256(b"before\n").hexdigest()
        assert files["generated.log"]["expected_sha256"] == "absent"
        diff = query(token, dict(inspect, path="changed.txt", view="diff", offset=0))
        assert "-before" in diff["text"] and "+after" in diff["text"], diff
        content = query(token, dict(inspect, path="out.jar", view="bytes", offset=0))
        import base64
        raw = base64.b64decode(content["data"])
        assert len(raw) == files["out.jar"]["size"] and hashlib.sha256(raw).hexdigest() == files["out.jar"]["sha256"]
        declined = developer(token, "python3", "tests", [], archive, execution_id=str(uuid.uuid4()), issued=issued,
                             outputs=["../secret.txt"])
        assert declined["status"] == "rejected"
        with socket.create_connection(ADDRESS, timeout=6) as sock:
            running_id = str(uuid.uuid4())
            initial, nonces = developer_request(sock, token, "python3", "tests", [], snapshot([("test_wait.py", test_code)]),
                                                execution_id=running_id, issued=int(time.time()))
            assert initial is None
            receipt_query = dict(mode="job", executionId=running_id)
            active = query(token, dict(receipt_query, action="status"))
            assert active["status"] == "running", active
            query(token, dict(receipt_query, action="cancel"))
            cancelled = read_signed(sock, token, *nonces)
            assert cancelled["status"] == "cancelled", cancelled
            assert query(token, dict(receipt_query, action="status")) == cancelled

        result, _ = ask(token, "printf Before; sleep 3; touch approved-run", timeout=1)
        assert result["status"] == "timeout" and result["output"].startswith("Before"), result
        assert not result["detached"], result
        time.sleep(2.1)
        assert not marker.exists()
        assert not late.exists()
        assert not list((home / ".kent-bridge").glob("check-*"))

        server.terminate()
        server.wait(timeout=5)
        output, errors = server.communicate()
        assert not errors and token not in output
        server = subprocess.Popen([sys.executable, "-u", "-B", "-c", start, tmp, shutil.which("bash")],
                                  cwd=BASE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        assert "KENT BRIDGE" in server.stdout.readline().decode()
        assert query(token, dict(mode="job", action="status", executionId=execution)) == first
        assert query(token, inspect) == listing
        assert count.read_text() == "1"
        print("PASS: Termux readiness while busy, duplicate startup, authentication, replay rejection, "
              "cwd, argv policy, snapshot integrity, separate output, compilation, timeout, cancellation, capabilities and durable execution receipts, helper restart, paged diff and verified artifact")
    finally:
        server.terminate()
        server.wait(timeout=5)
        output, errors = server.communicate()
        if "token" in locals():
            assert token not in output and token not in errors
        assert not errors, errors
