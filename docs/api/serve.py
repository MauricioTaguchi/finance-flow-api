"""Visualização local e somente leitura. O servidor não encaminha chamadas à API."""
import argparse
import base64
import hashlib
import io
import tarfile
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

VERSION = "5.36.0"
SHA512 = "Lt6/Kb0gXmLdiabLhvso4VdJP9V7qJWB0zh0gzeXUV3+CMOTzMmvpJRSXN7EAjfwixwmoi9ezDbLHiexC7lA9A=="
ARCHIVE = f"swagger-ui-dist-{VERSION}.tgz"
CACHE = Path.home() / ".cache" / "swagger-ui-dist" / ARCHIVE
SPEC = Path(__file__).with_name("openapi.json")
HOST = "127.0.0.1"
HTML = """<!doctype html>
<html lang="pt-BR"><head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width,initial-scale=1">
  <title>Referência da API</title>
  <link rel="stylesheet" href="/swagger-ui.css">
  <style>
    @media (max-width: 700px) {
      .swagger-ui .responses-table, .swagger-ui .responses-table > * {display: block}
      .swagger-ui .responses-table > * > tr {display: grid; grid-template-columns: minmax(0, 1fr)}
      .swagger-ui .responses-table td {overflow-wrap: anywhere}
      .swagger-ui .responses-table .response-col_links {display:none}
      .swagger-ui .parameters-container, .swagger-ui .model-box {overflow-x:auto}
      .swagger-ui .opblock .opblock-section-header {flex-wrap:wrap; gap:8px}
    }
  </style>
  <script defer src="/swagger-ui-bundle.js"></script>
  <script defer src="/viewer.js"></script>
</head><body style="margin:0">
  <main id="swagger-ui"></main>
</body></html>"""
JS = """
const hide = () => () => null;
SwaggerUIBundle({
  dom_id: "#swagger-ui",
  url: "/openapi.json",
  validatorUrl: null,
  queryConfigEnabled: false,
  persistAuthorization: false,
  supportedSubmitMethods: [],
  deepLinking: true,
  filter: true,
  plugins: [() => ({wrapComponents: {
    authorizeBtn: hide, authorizeOperationBtn: hide, authorizationPopup: hide
  }})]
});
"""


def load_assets(download):
    if download:
        url = f"https://registry.npmjs.org/swagger-ui-dist/-/{ARCHIVE}"
        with urllib.request.urlopen(url, timeout=30) as response:
            package = response.read(8 * 1024 * 1024)
    elif CACHE.is_file():
        package = CACHE.read_bytes()
    else:
        raise SystemExit("Execute primeiro com --download ou coloque o pacote verificado em " + str(CACHE))
    if hashlib.sha512(package).digest() != base64.b64decode(SHA512):
        raise SystemExit("SHA-512 divergente. O pacote foi recusado.")
    if download:
        CACHE.parent.mkdir(parents=True, exist_ok=True)
        CACHE.write_bytes(package)

    with tarfile.open(fileobj=io.BytesIO(package), mode="r:gz") as archive:
        return {
            "/": ("text/html", HTML.encode()),
            "/viewer.js": ("text/javascript", JS.encode()),
            "/openapi.json": ("application/json", SPEC.read_bytes()),
            "/swagger-ui.css": ("text/css", archive.extractfile("package/swagger-ui.css").read()),
            "/swagger-ui-bundle.js": (
                "text/javascript", archive.extractfile("package/swagger-ui-bundle.js").read()
            ),
        }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--download", action="store_true", help="Baixar o pacote fixado do registro npm")
    parser.add_argument("--port", type=int, default=8901)
    args = parser.parse_args()
    assets = load_assets(args.download)

    class Viewer(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_GET(self):
            if self.headers.get("Host") != f"{HOST}:{self.server.server_port}":
                self.send_error(403)
                return
            if self.path not in assets or self.headers.get("Authorization"):
                self.send_error(404)
                return
            media_type, data = assets[self.path]
            self.send_response(200)
            self.send_header("Content-Type", media_type + "; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header(
                "Content-Security-Policy",
                "default-src 'none'; connect-src 'self'; script-src 'self'; img-src 'self' data:; "
                "style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
            )
            self.end_headers()
            self.wfile.write(data)

    with ThreadingHTTPServer((HOST, args.port), Viewer) as server:
        print(f"Swagger UI em http://{HOST}:{server.server_port}/ · Ctrl+C para sair", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
