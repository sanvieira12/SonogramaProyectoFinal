"""Download public supplier media using Chrome-compatible TLS/HTTP (curl_cffi).

No browser profile, credentials, proxy, or CAPTCHA solver is used. The Java
caller validates the actual image/MP3 bytes before publishing the local file.
"""
import sys
from pathlib import Path
from urllib.parse import urlsplit, urlunsplit, urljoin


def supplier_url(value):
    parsed = urlsplit(value)
    if (parsed.scheme != "https" or parsed.hostname not in
            {"www.deejay.de", "www.vinylfuture.com"} or
            parsed.port is not None or parsed.username is not None or
            not parsed.path.startswith(("/images/", "/streamit/"))):
        raise ValueError("URL multimedia del proveedor inválida")
    return parsed


def download(url, output, limit, accept):
    from curl_cffi import requests

    parsed = supplier_url(url)
    # The current supplier player serves the same product IDs on its new host.
    url = urlunsplit(("https", "www.vinylfuture.com", parsed.path, parsed.query, ""))
    with requests.Session(impersonate="chrome") as session:
        for _ in range(4):
            supplier_url(url)
            response = session.get(url, timeout=30, stream=True, allow_redirects=False,
                                   headers={"Accept": accept})
            try:
                if response.status_code in (301, 302, 303, 307, 308):
                    url = urljoin(url, response.headers.get("location", ""))
                    continue
                if response.status_code != 200:
                    raise ValueError(f"HTTP {response.status_code}")
                content_type = response.headers.get("content-type", "").lower()
                expected = "image/" if accept.startswith("image/") else "audio/"
                if not content_type.startswith(expected):
                    raise ValueError("Tipo multimedia inválido: " + content_type)
                total = 0
                with output.open("wb") as target:
                    for chunk in response.iter_content():
                        total += len(chunk)
                        if total > limit:
                            raise ValueError("Asset supera el límite permitido")
                        target.write(chunk)
                if total == 0:
                    raise ValueError("Archivo multimedia vacío")
                return
            finally:
                response.close()
        raise ValueError("Demasiadas redirecciones multimedia")


if __name__ == "__main__":
    try:
        download(sys.argv[1], Path(sys.argv[2]), int(sys.argv[3]), sys.argv[4])
    except Exception as exc:
        print(f"{type(exc).__name__}: {exc}", file=sys.stderr)
        sys.exit(1)
