"""Read-only loopback probe for integration testing. Never contacts a paired service."""
import sys
from http.client import HTTPConnection

if __name__ == "__main__":
    if sys.argv[1:] != ["http://127.0.0.1:17841"]:
        sys.exit("Usage: python smoke.py http://127.0.0.1:17841")
    for path, expected in (("/healthz",204),("/pulse/nodes",401),("/pulse-edge/rss",401),
                           ("/pulse-edge/desktop",401),("/pulse-edge/desktop/link",401),
                           ("/pulse-edge/desktop/pair",401),
                           ("/backup/Litz-backup.zip",401),("/other",404)):
        conn = HTTPConnection("127.0.0.1", 17841, timeout=5)
        try:
            conn.request("GET",path)
            response = conn.getresponse()
            body = response.read()
            if response.status != expected or response.getheader("Cache-Control") != "no-store":
                raise SystemExit("Unexpected response for " + path)
            if expected == 401 and body:
                raise SystemExit("Authentication failure exposed a body")
        finally:
            conn.close()
    print("Health and private routes verified.")
