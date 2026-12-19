"""Local Linux host network only. The TLS proxy runs on the same machine."""
bind = "127.0.0.1:17847"
workers = 1
worker_class = "gthread"
threads = 24
timeout = 45
graceful_timeout = 30
control_socket_disable = True
worker_tmp_dir = "/tmp"
umask = 0o077
forwarded_allow_ips = "127.0.0.1"
forwarder_headers = ""
secure_scheme_headers = {"X-FORWARDED-PROTO": "https"}
limit_request_line = 1024
limit_request_fields = 40
limit_request_field_size = 4096
accesslog = None
errorlog = "/dev/null"
