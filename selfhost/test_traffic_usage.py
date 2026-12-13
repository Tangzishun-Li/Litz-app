import json
import socket
import unittest
from email.message import Message
from unittest.mock import patch, MagicMock

import traffic_usage as traffic


def req(url):
    return traffic.query(json.dumps({"url": url}).encode())


def answer(host):
    return (socket.AF_INET6 if ":" in host else socket.AF_INET, socket.SOCK_STREAM,
            6, "", (host, 443))


def reply(code, usage="", redirect=""):
    m = MagicMock()
    m.status = code
    m.headers = Message()
    m.__enter__.return_value = m
    if usage:
        m.headers.add_header("sUbScription-userinfo", usage)
    if redirect:
        m.headers.add_header("Location", redirect)
    return m


class TrafficTests(unittest.TestCase):
    def test_numeric_contract(self):
        self.assertEqual({"upload": 24, "download": 90, "expire": 1900000000, "total": 200},
                         traffic.parse([" Upload = 24 ; download=90", "total=200, expire=1900000000000"]))
        self.assertEqual({"total": 0, "expire": 0}, traffic.parse(["total=0;expire=0"]))
        self.assertEqual({"download": 1, "expire": 100}, traffic.parse(["invalid=1;total=-5;download=1.0;expire=100"]))
        self.assertFalse(traffic.parse(["download=1.5"]))
        self.assertFalse(traffic.parse(["other=x; upload=9999999999999999999;download=-1;expire=9999999999999999"]))
        self.assertFalse(traffic.parse(["upload=3;upload=7"]))
        self.assertFalse(traffic.parse([]))

    def test_only_https_public_destinations(self):
        with patch.object(traffic.socket, "getaddrinfo") as dns:
            for u in ["http://example.com/x", "https://localhost:80", "file:///a", "https://x.lan/",
                      "https://www.ex.com#x", "https://me:p@www.ex.com", "https://127.0.0.1\\@www.ex.com",
                      "https://a.example.com:0", "https://a.example.com:22", "https://a.ex.com/\nGET",
                      "https://a.ex.com:443//x", "https://a.ex.com/" + "x"*3001, None, 1]:
                self.assertEqual("unsupported", req(u)["status"])
            dns.assert_not_called()
        self.assertEqual(("public.example.com", 8443, "/get?a=b"), traffic.destination("https://PUBLIC.example.com:8443/get?a=b"))

    def test_all_dns_answers_checked_before_connect(self):
        with patch.object(traffic, "ResolvedTLS") as tls, patch.object(traffic.socket, "getaddrinfo") as dns:
            for addr in ["127.0.0.1", "10.0.0.2", "172.22.0.1", "169.254.169.254", "192.168.7.81",
                         "0.0.0.0", "100.64.0.1", "198.18.0.22", "224.0.0.1", "192.0.2.121", "fc00::f",
                         "::", "::1", "::ffff:127.0.0.1", "64:ff9b::7f00:1", "2002:7f00:1::", "ff00::",
                         "2001:db8::1", "192.0.2.121"]:
                dns.return_value = [answer("8.8.8.8"), answer(addr)]
                self.assertEqual({"status":"unsupported"}, req("https://sample.example.com/foo"))
            tls.assert_not_called()

    def test_pins_validated_address_with_original_hostname(self):
        with patch.object(traffic.socket,"socket") as factory, patch.object(traffic.ssl,"create_default_context") as context:
            c = traffic.ResolvedTLS("owner.example.org",443,(socket.AF_INET,"8.8.8.8"),5)
            c.connect()
            factory.return_value.connect.assert_called_once_with(("8.8.8.8",443))
            context.return_value.wrap_socket.assert_called_once_with(factory.return_value,server_hostname="owner.example.org")
            c.close()

    @patch.object(traffic.socket, "getaddrinfo", return_value=[answer("8.8.8.8")])
    @patch.object(traffic, "ResolvedTLS")
    def test_metadata_only(self,tls,dns):
        a, b = reply(302,redirect="/account"), reply(200,"upload=123;download=222;total=666;expire=1999101010;other=hidden")
        tls.return_value.getresponse.side_effect = [a,b]
        result = req("https://sub.example.org/user?token=very-secret")
        self.assertEqual({"status":"ok","usage":dict(upload=123,download=222,total=666,expire=1999101010)}, result)
        a.read.assert_not_called()
        b.read.assert_not_called()
        dns.assert_called_once()
        self.assertEqual(2,tls.return_value.close.call_count)

    @patch.object(traffic.socket, "getaddrinfo", return_value=[answer("8.8.8.8")])
    @patch.object(traffic, "ResolvedTLS")
    def test_errors_are_generic(self,tls,dns):
        for r, status in [(reply(302,redirect="https://other.example.com/token"),"redirect"),
                          (reply(200),"missing"), (reply(429),"limited"),(reply(401),"denied"),(reply(500),"unavailable")]:
            tls.return_value.getresponse.return_value = r
            self.assertEqual({"status":status},req("https://sub.example.org/user?token=very-secret"))
            r.read.assert_not_called()
        tls.return_value.getresponse.side_effect = OSError("https://sub.example.org/user?token=very-secret")
        self.assertEqual({"status":"unavailable"},req("https://sub.example.org/user?token=very-secret"))
        self.assertEqual({"status":"unsupported"},traffic.query(b'{"target":"secret"}'))
        self.assertEqual({"status":"unsupported"},traffic.query(b"not json"))
