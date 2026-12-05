"""India-only endpoint guard.

Purely lexical: the host in the URL is checked against an allow-list of India-hosted domains/suffixes
plus an explicit env override list. Nothing is resolved over the network (no DNS, no HTTP).
"""
from __future__ import annotations

import ipaddress
from dataclasses import dataclass
from urllib.parse import urlsplit

# PLACEHOLDER: a .in suffix is evidence of an Indian registrant, not of Indian hosting. Review before prod.
INDIA_HOST_SUFFIXES: tuple[str, ...] = (
    ".in",  # covers .gov.in, .nic.in, .co.in, .ac.in, bhashini.gov.in
    ".ap-south-1.amazonaws.com",  # AWS Mumbai
    ".ap-south-2.amazonaws.com",  # AWS Hyderabad
    ".centralindia.cloudapp.azure.com",
    ".southindia.cloudapp.azure.com",
)


class NonIndiaEndpointError(RuntimeError):
    """Raised when an adapter is configured with an endpoint outside the India allow-list."""


@dataclass(frozen=True)
class EndpointPolicy:
    allow_non_india: bool = False
    extra_allowed_hosts: tuple[str, ...] = ()  # exact hosts, or ".suffix" entries

    def is_allowed_host(self, host: str) -> bool:
        host = host.lower().rstrip(".")
        if not host:
            return False
        extras = tuple(h.lower().rstrip(".") for h in self.extra_allowed_hosts if h)
        if _is_ip(host):  # IP literals are only acceptable when explicitly listed
            return host in extras
        if any(host.endswith(sfx) for sfx in INDIA_HOST_SUFFIXES):
            return True
        for entry in extras:
            if host == entry or (entry.startswith(".") and (host.endswith(entry) or host == entry[1:])):
                return True
        return False

    def check(self, adapter: str, url: str) -> None:
        if self.allow_non_india:
            return
        parts = urlsplit(url)
        host = parts.hostname or ""
        if parts.scheme not in ("http", "https") or not self.is_allowed_host(host):
            raise NonIndiaEndpointError(
                f"adapter '{adapter}' endpoint host '{host or url}' is not on the India allow-list; "
                "set ALLOW_NON_INDIA_ENDPOINTS=true or add the host to EXTRA_ALLOWED_ENDPOINT_HOSTS "
                "only after a data-residency review"
            )


def _is_ip(host: str) -> bool:
    try:
        ipaddress.ip_address(host.strip("[]"))
        return True
    except ValueError:
        return False
