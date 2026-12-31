"""Identity regression checks, with no APK, network, account or signing key."""
import plistlib
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from preflight import check_sources, gradle
import release_history as releases


class PublishedVersions(unittest.TestCase):
    def test_one_code_and_predecessor_per_stable_apk(self):
        releases.check_history()
        self.assertEqual("5.3.0", releases.version_row("5.3.1", 40)[1])
        self.assertEqual("5.3.1", releases.version_row("5.3.2", 41)[1])
        self.assertEqual("5.3.2", releases.version_row("5.3.3", 42)[1])
        self.assertEqual(
            (43, "5.3.3", "6d2ab40664d18595f8da18bbe122476b49d3f9fbd551a7fb08fbc27bfc37700a"),
            releases.version_row("5.3.4", 43),
        )
        self.assertEqual(
            (44, "5.3.4", "3c398eca7ff1982abbfd876fe17f3c20c3235b82c4a254d49322b812f2831695"),
            releases.version_row("5.3.5", 44),
        )
        self.assertEqual(
            (45, "5.3.5", "72610ca168153f16e05a73f9c0be1b786af06dc4c898f31eeaae529b8c01a228"),
            releases.version_row("5.3.6", 45),
        )
        self.assertEqual(
            (46, "5.3.6", "9448987e4c2a765c95898e30036cad60382d48617cd4a1fb5daac8194cf69d75"),
            releases.version_row("5.3.7", 46),
        )
        self.assertNotIn("5.3.7", releases.STABLE)
        self.assertEqual(
            (47, "5.3.6", "9448987e4c2a765c95898e30036cad60382d48617cd4a1fb5daac8194cf69d75"),
            releases.version_row("5.3.8", 47),
        )
        self.assertEqual(
            (48, "5.3.8", "66095957c59638f34caf32a0fb94f15e4be43b40f3e34e485aaf5ac0c0bcd989"),
            releases.version_row("5.3.9", 48),
        )
        self.assertEqual(
            (49, "5.3.9", "382c564d7ad87365c582737b20be9fa021b38833bbb72090619457fd54ca1ad1"),
            releases.version_row("5.3.10", 49),
        )
        self.assertEqual(
            (50, "5.3.10", "c09776b8259a7e1878e1230365fc7dd07bbfb7df005c743bbf98fc75b3840540"),
            releases.version_row("5.3.11", 50),
        )
        self.assertEqual(
            (51, "5.3.11", "e347c1cb5a6498839d337a51c5bfdccf25a667a57fd5172e2f437f508cab2823"),
            releases.version_row("5.3.12", 51),
        )
        self.assertEqual(
            (52, "5.3.12", "3f50cc3ddd773aa324495823669c11b99b2421d0501882978d9399ddeb417cf0"),
            releases.version_row("5.3.13", 52),
        )
        self.assertEqual(
            (54, "5.3.13", "61a83cc85f1dc3d878b8f8568bb31fa82e08c8c4918c10e43f99db3b1bbccf04"),
            releases.version_row("5.3.14", 54),
        )
        self.assertEqual(
            (55, "5.3.14", "d52b3051f970ada586986165355240fe507a6615c8cde99fd7800e20507e319b"),
            releases.version_row("5.4.0", 55),
        )
        self.assertEqual(
            (56, "5.4.0", "32d4bd6e385e8b9ab2a8a29a080c324836d5cdd6cb5ee57c6bfeb932c0105ce5"),
            releases.version_row("5.4.1", 56),
        )
        self.assertEqual(
            (57, "5.4.1", "c761c32f3a40443af2d8135b0c311cd2be5cb094e7da24f2f8c3e32eca65de1e"),
            releases.version_row("5.4.2", 57),
        )
        self.assertEqual(
            (58, "5.4.2", "19f952f664abb2747b92c9b43fec7dafcfb0a32638cd4f626d320dadf690e20d"),
            releases.version_row("5.4.3", 58),
        )
        with patch.dict(releases.TRIALS, {"5.3.7": releases.STABLE["5.3.8"]}):
            with self.assertRaises(ValueError):
                releases.check_history()
        for version, (code, source, digest) in releases.STABLE.items():
            self.assertEqual((code, source, digest), releases.check_apk(
                f"package: name='site.litzs.pulse' versionCode='{code}' versionName='{version}' targetSdkVersion='37'"
            ))
            with self.assertRaises(ValueError):
                releases.version_row(version, code - 1)

    def test_preview_matrix_and_direct_upgrade(self):
        self.assertEqual(4, len(releases.PREVIEWS))
        for name in releases.PREVIEWS:
            self.assertEqual("5.2.3", releases.version_row(name, 38)[1])
        self.assertEqual("5.2.3", releases.version_row("5.3.0", 39)[1])
        for name in ("5.2.4-video", "5.2.4", "../5.3.0", "5.3.1-unregistered"):
            with self.assertRaises(ValueError):
                releases.version_row(name, 38)

    def test_signed_integrated_upgrade_uses_the_preview_apk_itself(self):
        name = "5.3.14-preview.1"
        self.assertEqual(
            (name, "fa3023125187c9d9644c9110538c7831dcdbbdb26d664fcd3836c8125d5308a2"),
            releases.integrated_prior("5.3.14", "54"),
        )
        for version, code in (("5.3.13", 52), (name, 53), ("5.3.14", 53),
                              ("5.4.0", 55), ("5.4.1", 56), ("5.4.2", 57), ("5.4.3", 58)):
            with self.assertRaises(ValueError):
                releases.integrated_prior(version, code)
        for wrong in ("", "short", releases.INTEGRATED[name][2]):
            with patch.dict(releases.SIGNED_PREVIEWS, {name: wrong}), self.assertRaises(ValueError):
                releases.integrated_prior("5.3.14", 54)

    def test_integrated_preview_has_its_own_code_and_signed_predecessor(self):
        version = "5.3.14-preview.1"
        self.assertEqual("5.3.13", releases.version_row(version, 53)[1])
        self.assertEqual(releases.version_row(version, 53)[1:], releases.version_row("5.3.14", 54)[1:])
        with self.assertRaises(ValueError):
            releases.version_row("5.3.14", 53)
        self.assertNotIn(version, releases.STABLE)
        with self.assertRaises(ValueError):
            releases.version_row(version, 52)
        with patch.dict(releases.INTEGRATED, {version: releases.STABLE["5.3.13"]}):
            with self.assertRaises(ValueError):
                releases.check_history()

    def test_mismatched_package_digest_or_broken_upgrade_chain(self):
        with self.assertRaises(ValueError):
            releases.check_apk("package: name='site.example.alt' versionCode='40' versionName='5.3.1'")
        for previous, digest in (("5.2", "0"*64), ("5.3.0", "truncated")):
            with patch.dict(releases.STABLE, {"5.3.1": (40, previous, digest)}):
                with self.assertRaises(ValueError):
                    releases.check_history()

    def test_preview_exit_requires_the_exact_current_main_build(self):
        def manifest(version, code):
            return f"package: name='site.litzs.pulse' versionCode='{code}' versionName='{version}'"

        latest = next(reversed(releases.STABLE))
        code = releases.STABLE[latest][0]
        self.assertEqual((latest, code), releases.preview_target(manifest(latest, code)))
        previous = [(name, row[0]) for name, row in releases.STABLE.items() if name != latest]
        for row in [*previous, ("5.2.4-music", 38), ("5.3.14-preview.1", 53),
                    ("5.4.0-preview.1", 55), ("5.4.1-preview.1", 56),
                    ("5.4.2-preview.1", 57), ("5.4.3-preview.1", 58), (latest, code - 1)]:
            with self.assertRaises(ValueError):
                releases.preview_target(manifest(*row))

    def test_mac_bundle_and_widget_share_the_same_version_and_build(self):
        resources = Path(__file__).resolve().parents[2] / "macos" / "Resources"
        host = plistlib.loads((resources / "Info.plist").read_bytes())
        widget = plistlib.loads((resources / "Widget.plist").read_bytes())
        for key in ("CFBundleShortVersionString", "CFBundleVersion"):
            self.assertTrue(host[key])
            self.assertEqual(host[key], widget[key])

    def test_preflight_catches_truncated_code_and_broken_resources(self):
        with TemporaryDirectory() as temp:
            app = Path(temp) / "app"
            app.mkdir()
            source = app / "Session.kt"
            for bad in (b"", b"   \n", b"a\x00b", b"<<<<<<< HEAD\r\n"):
                source.write_bytes(bad)
                with self.assertRaises(SystemExit):
                    check_sources([source])
            resource = app / "widget.xml"
            resource.write_text("<layout><item></layout>", encoding="utf-8")
            with self.assertRaises(SystemExit):
                check_sources([resource])
            resource.write_text("<layout><item/></layout>", encoding="utf-8")
            check_sources([resource])

    def test_gradle_cannot_mix_two_releases(self):
        source = ('versionName = if (migrationFile == null) "5.3.1" else "4.1"\n'
                  'versionCode = if (migrationFile == null) 40 else 18')
        self.assertEqual(("5.3.1", "40"), gradle(source))
        with self.assertRaises(ValueError):
            gradle(source.replace(" 40 ", " 39 "))


if __name__ == "__main__":
    unittest.main()
