"""Read-only totals, no hostname, addresses, users, processes or command receiver."""
import os
import time
from pathlib import Path
from urllib.request import build_opener, HTTPRedirectHandler
import psutil

class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


http = build_opener(NoRedirect)


def samples():
    previous = psutil.net_io_counters()
    start = time.monotonic()
    while True:
        cpu = psutil.cpu_percent(interval=1)
        ram = psutil.virtual_memory()
        disk = psutil.disk_usage(os.environ.get("LITZ_VOLUME",Path.home().anchor))
        net = psutil.net_io_counters()
        now = time.monotonic()
        elapsed = max(.001, now - start)
        sample = {
            "cpu": cpu, "cores": psutil.cpu_count() or 1,
            "memory": ram.percent, "memory_gb": round(ram.total / 2**30, 2),
            "disk": round(100 * disk.used / disk.total, 1), "disk_gb": round(disk.total / 2**30, 1),
            "rx": round(max(0, net.bytes_recv - previous.bytes_recv) / elapsed / 1024, 1),
            "tx": round(max(0, net.bytes_sent - previous.bytes_sent) / elapsed / 1024, 1),
            "uptime": max(0, int(time.time() - psutil.boot_time())),
        }
        # Optional for both the local gateway and the standalone collector.
        # Existing installations keep sending only rates until explicitly enabled.
        if os.environ.get("LITZ_MONITOR_COUNTERS") == "1":
            sample.update(rx_bytes=net.bytes_recv, tx_bytes=net.bytes_sent)
        yield sample
        previous, start = net, now
        time.sleep(max(0, 9 - (time.monotonic() - now)))
