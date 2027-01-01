import ssl
from urllib.request import getproxies

import httpx

from .local_dns import WifiDnsTransport


def build_http_client(
    *,
    timeout: float | httpx.Timeout = 10.0,
    follow_redirects: bool = True,
    verify: bool | str | ssl.SSLContext = True,
    wifi_dns_fallback: bool = False,
) -> httpx.Client:
    """Centralized HTTP client factory with secure defaults (TLS verification enabled).

    wifi_dns_fallback suits portal hosts, whose names may exist only on the local network.
    """
    # httpx ignores proxy environment variables once it is given a transport.
    transport = WifiDnsTransport(verify=verify) if wifi_dns_fallback and not getproxies() else None
    return httpx.Client(
        timeout=timeout,
        follow_redirects=follow_redirects,
        verify=verify,
        transport=transport,
    )
