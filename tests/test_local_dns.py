import socket
import struct
import subprocess
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest

from camp_fi.models import LoginStatus
from camp_fi.net import captive, local_dns
from camp_fi.net.probes import ConnectivityStatus, ProbeResult

# ".invalid" never resolves, like a campus-only name on a public DNS server.
PORTAL_HOST = "portal.invalid"


@pytest.fixture
def campus_dns(monkeypatch):
    """A DNS server that knows only PORTAL_HOST."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.bind(("127.0.0.1", 0))

    def serve():
        while True:
            try:
                packet, client = sock.recvfrom(512)
            except OSError:
                return
            known = b"\x06portal\x07invalid\x00" in packet
            flags, answers = (0x8180, 1) if known else (0x8183, 0)
            reply = packet[:2] + struct.pack("!HHHHH", flags, 1, answers, 0, 0) + packet[12:]
            if known:
                reply += struct.pack("!HHHIH", 0xC00C, 1, 1, 60, 4) + socket.inet_aton("127.0.0.1")
            sock.sendto(reply, client)

    threading.Thread(target=serve, daemon=True).start()
    monkeypatch.setattr(local_dns, "DNS_PORT", sock.getsockname()[1])
    yield "127.0.0.1"
    sock.close()


@pytest.fixture
def portal():
    requests = []

    class Handler(BaseHTTPRequestHandler):
        def reply(self, body):
            requests.append((self.command, self.headers["Host"]))
            self.send_response(200)
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            self.reply(b'<form action="/auth" method="POST"><input name="user"><input type="password" name="pass"></form>')

        def do_POST(self):
            self.rfile.read(int(self.headers["Content-Length"]))
            self.reply(b"<p>Signed in</p>")

        def log_message(self, format, *args):
            pass

    server = HTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    yield server.server_port, requests
    server.shutdown()
    server.server_close()


def _login(port):
    return captive.execute_login(
        f"http://{PORTAL_HOST}:{port}/login", "me", "secret",
        probe_fn=lambda: ProbeResult(ConnectivityStatus.INTERNET),
    )


def test_login_uses_wifi_dns_when_system_dns_lacks_the_portal(campus_dns, portal, monkeypatch):
    port, requests = portal
    monkeypatch.setattr(local_dns, "get_wifi_dns_servers", lambda: [campus_dns])

    assert _login(port).succeeded
    assert requests == [("GET", f"{PORTAL_HOST}:{port}"), ("POST", f"{PORTAL_HOST}:{port}")]


def test_login_reports_network_error_when_no_dns_knows_the_portal(campus_dns, portal, monkeypatch):
    port, requests = portal
    monkeypatch.setattr(local_dns, "get_wifi_dns_servers", lambda: [])

    assert _login(port).status is LoginStatus.NETWORK_ERROR
    assert requests == []
    assert local_dns.query_ipv4(campus_dns, "other.invalid") is None


def test_wifi_dns_servers_ignore_other_devices(monkeypatch):
    output = (
        "GENERAL.TYPE:bridge\nIP4.DNS[1]:10.9.9.9\n\n"
        "GENERAL.TYPE:wifi\nIP4.DNS[1]:192.0.2.1\nIP4.DNS[2]:8.8.8.8\n\n"
        "GENERAL.TYPE:loopback\n"
    )
    monkeypatch.setattr(local_dns.shutil, "which", lambda _: "/usr/bin/nmcli")
    monkeypatch.setattr(local_dns.subprocess, "run", lambda *a, **k: subprocess.CompletedProcess(a, 0, output))
    assert local_dns.get_wifi_dns_servers() == ["192.0.2.1", "8.8.8.8"]
