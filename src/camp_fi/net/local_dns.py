"""Look up portal names with the DNS servers the Wi-Fi network handed out.

A campus portal name often exists only on the campus DNS server. When the
system resolver is using a public server instead, it reports that the name does
not exist and login cannot start, so the network's servers are asked directly.
"""
import logging
import secrets
import shutil
import socket
import struct
import subprocess

import httpx

logger = logging.getLogger("camp-fi")

DNS_PORT = 53


def get_wifi_dns_servers() -> list[str]:
    """Return the IPv4 DNS servers NetworkManager holds for connected Wi-Fi devices."""
    if not shutil.which("nmcli"):
        return []
    try:
        result = subprocess.run(
            ["nmcli", "-t", "-f", "GENERAL.TYPE,IP4.DNS", "dev", "show"],
            capture_output=True, text=True, check=True, timeout=5,
        )
    except (subprocess.SubprocessError, OSError):
        return []
    servers = []
    is_wifi = False
    for line in result.stdout.splitlines():
        key, _, value = line.partition(":")
        if key == "GENERAL.TYPE":
            is_wifi = value == "wifi"
        elif is_wifi and key.startswith("IP4.DNS") and value:
            servers.append(value)
    return servers


def _skip_name(packet: bytes, pos: int) -> int:
    while packet[pos]:
        if packet[pos] & 0xC0 == 0xC0:  # a two-byte pointer ends the name
            return pos + 2
        pos += packet[pos] + 1
    return pos + 1


def query_ipv4(server: str, host: str, timeout: float = 1.0) -> str | None:
    """Ask one DNS server for a host's IPv4 address; None when it has no answer."""
    try:
        query_id = secrets.randbits(16)
        labels = [label.encode("idna") for label in host.rstrip(".").split(".")]
        question = b"".join(bytes([len(label)]) + label for label in labels) + b"\0" + struct.pack("!HH", 1, 1)
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.settimeout(timeout)
            sock.connect((server, DNS_PORT))  # only this server's replies are accepted
            sock.send(struct.pack("!HHHHHH", query_id, 0x0100, 1, 0, 0, 0) + question)
            packet = sock.recv(4096)

        reply_id, flags, _, answers, _, _ = struct.unpack_from("!HHHHHH", packet)
        is_reply, error_code = flags & 0x8000, flags & 0x000F
        if reply_id != query_id or not is_reply or error_code or packet[12:12 + len(question)] != question:
            return None
        pos = 12 + len(question)
        for _ in range(answers):
            pos = _skip_name(packet, pos)
            rtype, rclass, _, length = struct.unpack_from("!HHIH", packet, pos)
            pos += 10
            if (rtype, rclass, length) == (1, 1, 4):
                return socket.inet_ntoa(packet[pos:pos + 4])
            pos += length
    except (OSError, UnicodeError, ValueError, struct.error, IndexError):
        pass
    return None


def resolve_on_wifi(host: str) -> str | None:
    """Return the first address any of the Wi-Fi network's DNS servers gives for host."""
    for server in get_wifi_dns_servers():
        address = query_ipv4(server, host)
        if address:
            return address
    return None


def _is_name_error(exc: BaseException | None) -> bool:
    while exc:
        if isinstance(exc, socket.gaierror):
            return True
        exc = exc.__cause__ or exc.__context__
    return False


class WifiDnsTransport(httpx.HTTPTransport):
    """HTTP transport that falls back to the Wi-Fi network's DNS when a name is not found.

    Retrying is safe even for a login POST: a failed lookup means nothing was sent.
    """

    def __init__(self, **kwargs):
        super().__init__(**kwargs)
        self._addresses: dict[str, str] = {}

    def handle_request(self, request: httpx.Request) -> httpx.Response:
        host = request.url.host
        if host not in self._addresses:
            try:
                return super().handle_request(request)
            except httpx.ConnectError as exc:
                address = resolve_on_wifi(host) if _is_name_error(exc) else None
                if not address:
                    raise
                logger.info("System DNS could not find %s; using the Wi-Fi network's DNS answer.", host)
                self._addresses[host] = address
        # The Host header and the TLS certificate check keep using the original name.
        return super().handle_request(
            httpx.Request(
                request.method,
                request.url.copy_with(host=self._addresses[host]),
                headers=request.headers,
                stream=request.stream,
                extensions={**request.extensions, "sni_hostname": host},
            )
        )
