import importlib.util
import sys
import tempfile
import types
import unittest
from pathlib import Path
from unittest.mock import patch

sys.dont_write_bytecode = True

source = Path(__file__).parents[2] / 'main/resources/media/download_supplier_media.py'
spec = importlib.util.spec_from_file_location('supplier_media', source)
media = importlib.util.module_from_spec(spec)
spec.loader.exec_module(media)


class Response:
    def __init__(self, status=200, content_type='audio/mpeg', chunks=(b'ID3audio',), location=None):
        self.status_code = status
        self.headers = {'content-type': content_type, 'location': location}
        self.chunks = chunks
        self.closed = False

    def iter_content(self):
        yield from self.chunks

    def close(self):
        self.closed = True


class SupplierMediaTest(unittest.TestCase):
    def run_download(self, responses, limit=100, accept='audio/mpeg'):
        calls = []
        class Session:
            def __init__(self, **kwargs):
                pass
            def __enter__(self):
                return self
            def __exit__(self, *args):
                pass
            def get(self, url, **kwargs):
                calls.append((url, kwargs))
                return responses.pop(0)
        fake = types.ModuleType('curl_cffi')
        fake.requests = types.SimpleNamespace(Session=Session)
        with tempfile.TemporaryDirectory() as tmp, patch.dict(sys.modules, {'curl_cffi': fake}):
            output = Path(tmp) / 'asset'
            media.download('https://www.deejay.de/streamit/5/7/1165657a.mp3', output, limit, accept)
            return output.read_bytes(), calls

    def test_normalizes_audio_host_and_closes_response(self):
        response = Response()
        data, calls = self.run_download([response])
        self.assertEqual(data, b'ID3audio')
        self.assertEqual(calls[0][0], 'https://www.vinylfuture.com/streamit/5/7/1165657a.mp3')
        self.assertFalse(calls[0][1]['allow_redirects'])
        self.assertTrue(response.closed)

    def test_rejects_html_instead_of_audio(self):
        with self.assertRaisesRegex(ValueError, 'Tipo multimedia'):
            self.run_download([Response(content_type='text/html')])

    def test_enforces_streaming_size_limit(self):
        with self.assertRaisesRegex(ValueError, 'límite'):
            self.run_download([Response(chunks=(b'1234', b'5678'))], limit=6)

    def test_rejects_redirect_outside_supplier(self):
        with self.assertRaisesRegex(ValueError, 'URL multimedia'):
            self.run_download([Response(status=302, location='https://localhost/private')])

    def test_reports_forbidden_and_closes_response(self):
        response = Response(status=403)
        with self.assertRaisesRegex(ValueError, 'HTTP 403'):
            self.run_download([response])
        self.assertTrue(response.closed)

    def test_rejects_empty_body(self):
        with self.assertRaisesRegex(ValueError, 'vacío'):
            self.run_download([Response(chunks=())])



class SupplierPageTest(unittest.TestCase):
    def test_public_html_client_checks_redirect_hosts_and_writes_only_html(self):
        source = Path(__file__).parents[2] / 'main/resources/media/fetch_supplier_page.py'
        fake = types.ModuleType('curl_cffi')
        fake.requests = types.SimpleNamespace()
        with patch.dict(sys.modules, {'curl_cffi': fake}):
            spec = importlib.util.spec_from_file_location('supplier_page', source)
            module = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(module)
        calls = []
        responses = [Response(content_type='text/html', chunks=(b'<article>Test</article>',))]
        class Session:
            def __init__(self, **kwargs):
                pass
            def __enter__(self):
                return self
            def __exit__(self, *args):
                pass
            def get(self, url, **kwargs):
                calls.append(url)
                return responses.pop(0)
        fake.requests.Session = Session
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'page.html'
            module.fetch('https://www.deejay.de/CAT123', target)
            self.assertEqual(target.read_bytes(), b'<article>Test</article>')
            self.assertEqual(calls, ['https://www.vinylfuture.com/CAT123'])
            responses.append(Response(status=302, location='https://localhost/private'))
            with self.assertRaisesRegex(ValueError, 'URL'):
                module.fetch('https://www.deejay.de/CAT123', target)
            responses.append(Response(content_type='application/json'))
            with self.assertRaisesRegex(ValueError, 'HTML'):
                module.fetch('https://www.deejay.de/CAT123', target)

if __name__ == '__main__':
    unittest.main()
