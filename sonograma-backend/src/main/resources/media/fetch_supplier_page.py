"""Fetch a public supplier HTML page with Chrome-compatible HTTP/TLS."""
import sys
from pathlib import Path
from urllib.parse import urlsplit, urlunsplit, urljoin
from curl_cffi import requests


def checked(value):
    u = urlsplit(value)
    if (u.scheme != 'https' or u.hostname not in {'www.deejay.de', 'www.vinylfuture.com'}
            or u.port is not None or u.username is not None):
        raise ValueError('URL del proveedor inválida')
    return u


def fetch(url, target):
    u = checked(url)
    url = urlunsplit(('https', 'www.vinylfuture.com', u.path, u.query, ''))
    with requests.Session(impersonate='chrome') as session:
        for _ in range(4):
            checked(url)
            response = session.get(url, timeout=25, stream=True, allow_redirects=False)
            try:
                if response.status_code in (301, 302, 303, 307, 308):
                    url = urljoin(url, response.headers.get('location', ''))
                    continue
                if response.status_code != 200:
                    raise ValueError(f'HTTP {response.status_code}')
                if not response.headers.get('content-type', '').lower().startswith('text/html'):
                    raise ValueError('La respuesta no es HTML')
                total = 0
                with target.open('wb') as out:
                    for chunk in response.iter_content():
                        total += len(chunk)
                        if total > 5 * 1024 * 1024:
                            raise ValueError('Página demasiado grande')
                        out.write(chunk)
                if total == 0:
                    raise ValueError('Página vacía')
                return
            finally:
                response.close()
        raise ValueError('Demasiadas redirecciones')


if __name__ == '__main__':
    try:
        fetch(sys.argv[1], Path(sys.argv[2]))
    except Exception as exc:
        print(f'{type(exc).__name__}: {exc}', file=sys.stderr)
        sys.exit(1)
