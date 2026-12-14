import unittest
from unittest.mock import patch
from types import SimpleNamespace

import process_stats as costs

class ProcessTests(unittest.TestCase):
    def test_costs_are_grouped_opt_in_and_never_include_command_line(self):
        class Process:
            def __init__(self,name,size):
                self.value=name
                self.size=size
                self.pid=5
            def name(self):
                return self.value
            def cmdline(self):
                raise AssertionError("never touch arguments")
            def memory_info(self):
                return SimpleNamespace(rss=self.size)
            def cpu_times(self):
                return SimpleNamespace(user=1,system=1)
        procs=[Process("Media",1024),Process("media",2048),Process("Bad/path",8096),
            Process("Bad\x00Name",1010),Process("Studio",22),Process("C:\\config",42)]
        with patch.object(costs.psutil,"process_iter",return_value=procs):
            data=costs.probe(lambda t:None)
        self.assertEqual(data["skipped"],3)
        self.assertEqual(data["rows"][0],dict(name="Media",ram=3072,cpu=0,count=2))
        self.assertEqual(data,costs.clean(data))
        with self.assertRaises(ValueError):
            costs.clean(dict(data,cmd="unknown"))
        with self.assertRaises(ValueError):
            costs.clean(dict(data,rows=[dict(name="Bad",ram=-3,cpu=0,count=1)]))

    def test_tickets_deduplicate_expire_and_never_cross_hosts(self):
        now=[1]
        cache=costs.Snapshots(lambda:now[0])
        self.assertIsNone(cache.ticket("one"))
        self.assertTrue(cache.read("one")["waiting"])
        nonce=cache.ticket("one")
        self.assertTrue(cache.read("one")["waiting"])
        self.assertEqual(nonce,cache.ticket("one"))
        report=dict(rows=[],ms=40,total=0,skipped=1)
        job=dict(request=nonce,report=report)
        self.assertFalse(cache.submit("two",job))
        self.assertTrue(cache.submit("one",job))
        self.assertFalse(cache.submit("one",job))
        self.assertTrue(cache.read("one")["cached"])
        now[0]+=costs.TTL+1
        self.assertTrue(cache.read("one")["waiting"])
        self.assertNotEqual(cache.ticket("one"),nonce)
        now[0]+=costs.WAIT+1
        self.assertIsNone(cache.ticket("one"))
        with patch.object(costs,"probe",return_value=report) as probe:
            self.assertFalse(cache.read("local",True)["cached"])
            self.assertTrue(cache.read("local",True)["cached"])
            self.assertEqual(1,probe.call_count)
