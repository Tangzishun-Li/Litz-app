#!/usr/bin/env python3
"""Suggest development-stage verification lanes for a Git diff.

Usage:
    python -B tools/devcheck/route.py --base <SHA>

The tool is strictly read-only: it inspects the local Git repository relative
to ``--base`` (including staged, unstaged and untracked changes, renames and
deletions) and prints one JSON object with at least:

    {"full": bool, "suites": [...], "reasons": [...]}

It never runs CI, Gradle, Docker, emulators, or network requests.

Suite identifiers mirror the existing public verification gates:

* ``docs``        documentation/preflight documentation checks only
* ``build``       Verify Litz Android compile/unit/lint job
* ``gateway``     Verify Litz gateway (Python self-hosted service) job
* ``playback``    Verify Litz playback job (fnOS kit, Navidrome/relay)
* ``reader``      Android emulator suite from android-launch.sh
* ``workspace``   Android emulator suite from android-launch.sh
* ``music17``     Android 17 emulator suite from android-launch.sh
* ``startup``     Android cold-launch suite from android-launch.sh
* ``upgrade``     Android upgrade suite from android-launch.sh
* ``desktop``     desktop.yml: Rust Windows/macOS native tests, packaging and
                  the Python sync relay
* ``macos``       macos.yml: Swift Apple Silicon app and WidgetKit

Release-only ``signed``/``previews`` checks and the historical-only manual
tests are intentionally not selected for development-stage routing.
Authentication, shared/public data, workflow files, and anything that cannot
be classified safely always route to full verification (all suites).

``areas`` is an additional descriptive field (docs, swift-mac, rust-dual-end,
python-service, fnos, rss, music, widgets, reader, home, android, auth, public-data,
workflow, uncertain) used to distinguish the feature families requested by
the development workflow. Only ``full``, ``suites`` and ``reasons`` are the
required output contract.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable, Sequence

ALL_SUITES: tuple[str, ...] = (
    "docs",
    "build",
    "gateway",
    "playback",
    "desktop",
    "macos",
    "reader",
    "workspace",
    "music17",
    "startup",
    "upgrade",
)
ANDROID_SUITES: tuple[str, ...] = (
    "reader",
    "workspace",
    "music17",
    "startup",
    "upgrade",
)
ALL_AREAS: tuple[str, ...] = (
    "docs",
    "swift-mac",
    "rust-dual-end",
    "python-service",
    "fnos",
    "rss",
    "music",
    "widgets",
    "home",
    "reader",
    "android",
    "auth",
    "public-data",
    "workflow",
    "uncertain",
)


@dataclass(frozen=True)
class ChangedPath:
    """One changed path and its Git-style origin kind."""

    path: str
    kind: str = "modified"


@dataclass(frozen=True)
class _Rule:
    suites: tuple[str, ...] = ()
    areas: tuple[str, ...] = ()
    full_tag: str | None = None
    note: str = ""


def _suite_order(suites: Iterable[str]) -> tuple[str, ...]:
    wanted = set(suites)
    return tuple(s for s in ALL_SUITES if s in wanted)


def _area_order(areas: Iterable[str]) -> tuple[str, ...]:
    wanted = set(areas)
    return tuple(a for a in ALL_AREAS if a in wanted)


def _target(areas: Iterable[str], suites: Iterable[str], note: str = "") -> _Rule:
    return _Rule(
        suites=_suite_order(suites),
        areas=_area_order(areas),
        note=note,
    )


def _full(tag: str, note: str = "") -> _Rule:
    return _Rule(full_tag=tag, areas=(tag,), note=note)


# ---------------------------------------------------------------------------
# Normalized path families
# ---------------------------------------------------------------------------

_SHARED_ANDROID_FILES = {
    "app/src/main/java/site/litzs/pulse/data/settingsrepository.kt",
    "app/src/main/java/site/litzs/pulse/data/models.kt",
    "app/src/main/java/site/litzs/pulse/data/sections.kt",
    "app/src/main/java/site/litzs/pulse/data/statusrules.kt",
    "app/src/main/java/site/litzs/pulse/data/serviceprofile.kt",
    "app/src/main/java/site/litzs/pulse/data/pulseservice.kt",
    "app/src/main/java/site/litzs/pulse/data/remoteclient.kt",
    "app/src/main/java/site/litzs/pulse/data/gatewaylink.kt",
    "app/src/main/java/site/litzs/pulse/data/gatewaystatus.kt",
    "app/src/main/java/site/litzs/pulse/data/connectionrecovery.kt",
}

_SHARED_PUBLIC_FILES = {
    "license",
    "licence",
    "app/src/main/androidmanifest.xml",
    "gradle.properties",
    "gradlew",
    "gradlew.bat",
    "build.gradle.kts",
    "settings.gradle.kts",
    "app/build.gradle.kts",
    ".gitignore",
    ".gitattributes",
    "app/src/main/res/font/lxgw_wenkai_regular.ttf",
    "app/src/main/res/font/lxgw_wenkai_medium.ttf",
    "app/src/main/res/drawable-nodpi/art_coast.jpg",
    "app/src/main/assets/licenses/lxgwwenkai-ofl.txt",
    "selfhost/library_store.py",
    "selfhost/device_profile.py",
}

_AUTH_TOKENS = (
    "auth",
    "authorization",
    "identity",
    "credential",
    "keychain",
    "keystore",
    "secret",
    "signing",
    "signature",
    "proof",
    "vault",
    "cipher",
    "crypto",
    "entitlement",
    "token",
    "pairing",
    "oauth",
    "login",
    "device_access",
    "tls",
    "certificate",
    "cert",
    "protocol",
)

_MUSIC_TOKENS = (
    "music",
    "playback",
    "player",
    "lyric",
    "song",
    "album",
    "playlist",
    "audio",
    "queue",
    "flac",
    "waveform",
    "listening",
)

_RSS_TOKENS = ("rss", "feed", "feeds", "highlight", "briefing", "inbox")

_READER_TOKENS = (
    "reader",
    "reading",
    "book",
    "cover",
    "legado",
    "typesetter",
    "pagination",
)


def _path_validation_error(path: object) -> str | None:
    """Reject ambiguous/malformed changed paths without normalizing them."""

    if not isinstance(path, str):
        return "invalid path type"
    if not path:
        return "empty path"
    if path != path.strip():
        return "leading or trailing whitespace"
    if any(ord(ch) < 32 or ord(ch) == 127 for ch in path):
        return "control character in path"
    if "\\" in path:
        return "backslash path separator"
    if re.match(r"^[A-Za-z]:", path):
        return "drive-qualified path"
    if path.startswith("/") or path.endswith("/"):
        return "leading or trailing slash"
    segments = path.split("/")
    if any(segment == "" for segment in segments):
        return "empty path segment"
    if any(segment in {".", ".."} for segment in segments):
        return "dot path segment"
    return None


def _norm(path: str) -> str:
    # Validation happens before this function; never strip or rewrite segments.
    return path.lower()


def _has_token(low: str, tokens: Sequence[str]) -> bool:
    words = [w for w in re.split(r"[^a-z0-9]+", low) if w]
    joined = "_".join(words)
    for token in tokens:
        if any(w == token or w.startswith(token) for w in words):
            return True
        if token in joined:
            return True
    return False


def _is_doc_path(low: str) -> bool:
    if low.startswith("docs/") or low == "docs":
        return True
    if low in {"readme.md", "agents.md"}:
        return True
    if low.startswith(".github/"):
        return False
    return low.endswith((".md", ".markdown", ".rst", ".adoc"))


def _is_widget_path(low: str) -> bool:
    parts = low.split("/")
    base = parts[-1]
    return "widget" in parts or "widget" in base


def _is_rss_path(low: str) -> bool:
    parts = low.split("/")
    base = parts[-1]
    if any(part in {"rss", "feed", "feeds"} for part in parts) or "/rss/" in low:
        return True
    if base in {
        "readerinbox.kt",
        "readerarticle.kt",
        "readerdirectory.kt",
        "highlights.kt",
        "inboxmonitor.kt",
        "articleTools.kt",
        "feedoperations.kt",
    }:
        return True
    return any(
        base.startswith(prefix)
        for prefix in (
            "rss",
            "feed",
            "readerinbox",
            "readerarticle",
            "readerdirectory",
        )
    ) or _has_token(base, _RSS_TOKENS)


def _is_music_path(low: str) -> bool:
    base = low.split("/")[-1]
    return _has_token(base, _MUSIC_TOKENS) or any(
        part in {"music", "playback", "player", "lyrics"} for part in low.split("/")
    )


def _is_reader_path(low: str) -> bool:
    parts = low.split("/")
    base = parts[-1]
    if low.startswith("app/src/main/java/io/legado/"):
        return True
    if "reader" in parts:
        return True
    return base.startswith(
        (
            "reader",
            "reading",
            "book",
            "cover",
            "legado",
            "typesetter",
            "rule",
            "page",
        )
    ) or _has_token(base, _READER_TOKENS)


def _is_upgrade_path(low: str) -> bool:
    base = low.split("/")[-1]
    return base in {
        "appupdate.kt",
        "downloadreview.kt",
        "package_stream_test.kt",
        "packagestreamtest.kt",
        "gatewayroundtriptest.kt",
    } or base.startswith(
        (
            "release",
            "upgrade",
            "directupgrade",
            "upgradepath",
            "download",
        )
    )


def _is_startup_path(low: str) -> bool:
    base = low.split("/")[-1]
    return base in {
        "litzapplication.kt",
        "mainactivity.kt",
        "launchfixturetest.kt",
        "startupandcardstest.kt",
    } or base.startswith("launchfixture")


def _widget_rule(low: str, suites: set[str], areas: set[str]) -> _Rule:
    areas.add("widgets")
    areas.add("android")
    suites.add("build")
    suites.add("workspace")
    if _is_music_path(low):
        areas.add("music")
        suites.add("music17")
    if _is_rss_path(low):
        areas.add("rss")
        suites.update({"reader", "workspace", "music17"})
    return _target(areas, suites, "widgets")


def _rss_rule(areas: set[str], suites: set[str]) -> _Rule:
    areas.add("rss")
    areas.add("android")
    suites.update({"build", "reader", "workspace", "music17"})
    return _target(areas, suites, "rss")


def _music_rule(areas: set[str], suites: set[str]) -> _Rule:
    areas.add("music")
    areas.add("android")
    suites.update({"build", "workspace", "music17"})
    return _target(areas, suites, "music")


def _reader_rule(areas: set[str], suites: set[str], note: str = "reader") -> _Rule:
    areas.add("reader")
    areas.add("android")
    suites.update({"build", "reader"})
    return _target(areas, suites, note)


def _classify_android_resource(low: str) -> _Rule | None:
    # Widget/music/RSS-specific resources stay targeted; shared resources,
    # manifests, launcher icons, generic strings and unknown assets are full.
    if low.startswith("app/src/main/assets/reader/"):
        return _reader_rule(set(), set(), "reader asset")
    if low.startswith("app/src/main/assets/licenses/"):
        return _full("public-data", "shared license asset")
    if low.startswith("app/src/main/res/"):
        if _is_widget_path(low):
            return _widget_rule(low, set(), set())
        if _is_rss_path(low):
            return _rss_rule(set(), set())
        if _is_music_path(low):
            return _music_rule(set(), set())
        if _is_reader_path(low):
            return _reader_rule(set(), set())
        return _full("public-data", "shared Android resource")
    if low.startswith("app/src/main/assets/"):
        return _full("public-data", "shared Android asset")
    return None


def _classify_android_java(low: str) -> _Rule | None:
    if not low.startswith(("app/src/main/java/", "app/src/debug/java/", "app/src/release/java/")):
        return None
    if _is_widget_path(low):
        return _widget_rule(low, set(), set())
    if low.startswith("app/src/main/java/site/litzs/pulse/ui/"):
        # In Litz the Reader* Compose views host RSS. The book shelf is Reading*.
        view = low.rsplit("/", 1)[1]
        if view in {
            "homefeed.kt", "homefeedorder.kt", "homemedia.kt", "homereminders.kt",
            "homeupdates.kt", "homeupdatescache.kt", "orbitdock.kt", "pagemotion.kt",
            "workspace.kt", "modules.kt",
        }:
            return _target({"android", "home"}, {"build", "workspace"}, "home/navigation")
        if view in {
            "readeralerts.kt", "readercontrols.kt", "readerdiscovery.kt", "readerflow.kt",
            "readerhub.kt", "readerintervals.kt", "readermedia.kt", "readerpreferences.kt", "readersegments.kt",
            "readersheets.kt", "readerstream.kt", "readertransfer.kt", "articleswipe.kt",
        }:
            return _rss_rule(set(), set())
        if view == "readingmusic.kt":
            return _target({"android", "music", "reader"}, {"build", "reader", "music17"}, "reading audio")
        if view in {"shelfheader.kt", "shelffilters.kt", "shelfgrid.kt", "shelfoptions.kt"}:
            return _reader_rule(set(), set())
        if view in {"preferencesdesk.kt", "topicdesk.kt", "topicdeskstate.kt", "topiceditor.kt"}:
            return _target({"android"}, {"build", "workspace"}, "tools/settings")
    allowed_roots = (
        "app/src/main/java/site/litzs/pulse/rss/",
        "app/src/main/java/site/litzs/pulse/reader/",
        "app/src/main/java/site/litzs/pulse/ui/",
        "app/src/main/java/site/litzs/pulse/data/",
        "app/src/main/java/site/litzs/pulse/desktop/",
        "app/src/main/java/io/legado/",
    )
    top_level = low.startswith("app/src/main/java/site/litzs/pulse/") and "/" not in low[
        len("app/src/main/java/site/litzs/pulse/") :
    ]
    if not top_level and not low.startswith(allowed_roots):
        return None
    if low.startswith("app/src/main/java/io/legado/app/ui/rss/"):
        return _rss_rule(set(), set())
    if _is_rss_path(low):
        return _rss_rule(set(), set())
    if _is_music_path(low):
        return _music_rule(set(), set())
    if _is_reader_path(low) or low.startswith("app/src/main/java/io/legado/"):
        return _reader_rule(set(), set())
    if _is_upgrade_path(low):
        return _target({"android"}, {"build", "upgrade"}, "upgrade")
    if _is_startup_path(low):
        suites = {"build", "startup"}
        if low.split("/")[-1] in {"mainactivity.kt", "startupandcardstest.kt"}:
            suites.add("workspace")
        return _target({"android"}, suites, "startup")
    if low.startswith("app/src/main/java/site/litzs/pulse/desktop/"):
        return _target({"android"}, {"build", "workspace", "music17"}, "desktop actions")
    return None


def _classify_test_path(low: str) -> _Rule | None:
    if low.startswith("app/src/androidtest/"):
        base = low.split("/")[-1]
        if base in {"failureframe.kt", "framesamples.kt", "cloudaudiofixture.kt"}:
            return _target({"android"}, {"build", "workspace", "music17"}, "android test fixture")
        if base == "rssworkflowtest.kt":
            return _target({"android", "rss"}, {"build", "reader", "workspace", "music17"}, "rss")
        if base == "feedandwidgettest.kt":
            return _target({"android", "rss", "widgets"}, {"build", "workspace"}, "widgets/rss")
        if _is_widget_path(low) or any(
            token in base for token in ("widgetgalleryrenderer", "readingwidgettest")
        ):
            return _widget_rule(low, set(), set())
        if base.startswith(("music", "playerjourney", "cloudplaylist")):
            suites = {"build", "music17"}
            if base in {"musicshelfuitest.kt", "musicsetuptest.kt"}:
                suites.add("workspace")
            return _target({"android", "music"}, suites, "music")
        if base in {"readingperformanceTest".lower(), "readermigrationtest.kt"}:
            suites = {"build", "reader"}
            if base == "readingperformancetest.kt":
                suites.add("music17")
            if base == "readermigrationtest.kt":
                suites.add("upgrade")
            return _target({"android", "reader"}, suites, "reader")
        if base.startswith(
            (
                "reader",
                "reading",
                "coverart",
                "rulesubscription",
                "legadopages",
                "typesetter",
                "featurejourney",
                "legacyshelf",
            )
        ):
            return _reader_rule(set(), set())
        if base in {
            "directupgradetest.kt",
            "upgradepathtest.kt",
            "packagestreamtest.kt",
            "gatewayroundtriptest.kt",
        }:
            return _target({"android"}, {"build", "upgrade"}, "upgrade")
        if base == "launchfixturetest.kt":
            return _target({"android"}, {"build", "startup"}, "startup")
        if base == "startupandcardstest.kt":
            return _target(
                {"android"},
                {"build", "reader", "workspace", "upgrade", "music17", "startup"},
                "switch/startup identity",
            )
        if base in {
            "desktopactionstest.kt",
            "realtimesynctest.kt",
            "gatewaystatustest.kt",
            "interestjourneytest.kt",
            "interestsourcestest.kt",
            "beecounttest.kt",
            "beejourneytest.kt",
            "beevaulttest.kt",
            "beeprivatetest.kt",
            "syncmappingtest.kt",
            "lanexchangetest.kt",
        }:
            areas = {"android"}
            if base in {"interestjourneytest.kt", "interestsourcestest.kt"}:
                areas.add("rss")
            return _target(areas, {"build", "workspace", "music17"}, "shared Android 15/17")
        if base in {
            "navigationtest.kt",
            "phonestudiotest.kt",
            "previewdesktest.kt",
            "gallerytest.kt",
            "visualchecks.kt",
            "interactionregressiontest.kt",
            "mobileshelftest.kt",
            "quotastoragetest.kt",
            "quotaproviderstest.kt",
            "trafficdevicetest.kt",
            "archiveandstudiotest.kt",
            "distributiontest.kt",
            "opsbridgetest.kt",
            "opsuitest.kt",
            "beenavigationtest.kt",
        }:
            return _target({"android"}, {"build", "workspace"}, "workspace")
        return None
    if low.startswith("app/src/test/"):
        base = low.split("/")[-1]
        if _is_widget_path(low) or base.startswith(("widget", "fleet", "quota")):
            return _target({"android", "widgets"}, {"build", "workspace"}, "widgets JVM")
        if _is_music_path(low) or base.startswith(
            ("music", "lyric", "listening", "playbackorder", "playlist", "flac", "wordlyrics")
        ):
            return _target({"android", "music"}, {"build", "workspace", "music17"}, "music JVM")
        if _is_rss_path(low) or base.startswith(("briefing", "articletools", "incomingdocument")):
            return _target({"android", "rss"}, {"build", "reader", "workspace", "music17"}, "rss JVM")
        if _is_reader_path(low) or base.startswith(
            ("legado", "page", "record", "schedule", "searchsessions", "timereport")
        ):
            return _target({"android", "reader"}, {"build", "reader"}, "reader JVM")
        if _is_upgrade_path(low) or base.startswith(("release", "download")):
            return _target({"android"}, {"build", "upgrade"}, "upgrade JVM")
        return None
    return None


def _classify_path(raw_path: str) -> _Rule:
    path_error = _path_validation_error(raw_path)
    if path_error is not None:
        display = raw_path if isinstance(raw_path, str) else repr(raw_path)
        return _full("uncertain", f"{path_error}: {display!r}")
    low = _norm(raw_path)
    if not low:
        return _full("uncertain", "invalid or unresolved path")

    # Workflows and automation are always full.
    if low == ".github" or low.startswith(".github/"):
        return _full("workflow", "workflow/automation path")

    # Pure documentation is isolated before module code rules. Workflow files
    # above remain full even when they are Markdown.
    if _is_doc_path(low):
        return _target({"docs"}, {"docs"}, "docs-only")

    # Repository/build/public data triggers are conservative.
    if low in _SHARED_PUBLIC_FILES:
        return _full("public-data", "shared/public data or repository configuration")
    if low.startswith(("gradle/", "licenses/", "desktop/licenses/", "selfhost/licenses/")):
        return _full("public-data", "shared build, license or public asset")
    if low.startswith("app/src/main/res/font/") or low.endswith(
        (".p12", ".jks", ".keystore", ".pem")
    ):
        return _full("public-data", "shared font or signing material")
    if low.startswith("app/src/main/AndroidManifest.xml".lower()) or low.startswith(
        ("app/src/debug/AndroidManifest.xml".lower(), "app/src/release/AndroidManifest.xml".lower())
    ):
        return _full("public-data", "Android manifest/public configuration")
    if low.startswith("app/src/main/res/") or low.startswith("app/src/main/assets/"):
        resource_rule = _classify_android_resource(low)
        if resource_rule is not None:
            return resource_rule

    if _has_token(low, _AUTH_TOKENS):
        return _full("auth", "authentication/credential-sensitive path")

    if low in _SHARED_ANDROID_FILES:
        return _full("public-data", "shared Android data/identity contract")
    if low.startswith("app/src/main/java/site/litzs/pulse/data/"):
        # Feature-specific data files are classified below; anything else in
        # the shared data package is conservatively full.
        if _is_rss_path(low):
            return _rss_rule(set(), set())
        if _is_music_path(low):
            return _music_rule(set(), set())
        if _is_upgrade_path(low):
            return _target({"android"}, {"build", "upgrade"}, "upgrade")
        if _is_reader_path(low):
            return _reader_rule(set(), set())
        return _full("public-data", "shared Android data")
    if low.startswith("app/src/main/java/site/litzs/pulse/sync/"):
        return _full("public-data", "shared sync/account data")

    # Swift Mac and shared Mac assets.
    if low == "macos/tools/icon.swift":
        return _target({"swift-mac", "rust-dual-end"}, {"macos", "desktop"}, "shared Mac/desktop icon")
    if low.startswith("macos/"):
        if "/resources/" in low and low.endswith(".plist"):
            return _full("public-data", "Mac app/extension configuration")
        areas = {"swift-mac"}
        if _is_widget_path(low):
            areas.add("widgets")
        return _target(areas, {"macos"}, "Swift Mac")

    # Rust desktop/sync and its shared relay.
    if low.startswith("desktop/"):
        areas = {"rust-dual-end"}
        if _is_music_path(low):
            areas.add("music")
        if _is_rss_path(low):
            areas.add("rss")
        if _is_widget_path(low):
            areas.add("widgets")
        return _target(areas, {"desktop"}, "Rust dual-end Windows/macOS")
    if low.startswith("selfhost/sync/"):
        return _target(
            {"rust-dual-end", "python-service"},
            {"desktop", "gateway"},
            "desktop sync relay (shared by Rust desktop verification)",
        )

    # fnOS kit/playback and Python self-hosted service.
    if low.startswith("selfhost/fnos/"):
        areas = {"fnos", "python-service"}
        if _is_music_path(low):
            areas.add("music")
        return _target(areas, {"playback", "gateway"}, "fnOS playback/relay")
    if low.startswith("selfhost/"):
        areas = {"python-service"}
        suites = {"gateway"}
        if _is_rss_path(low) or low.endswith("/feeds.py"):
            areas.add("rss")
        if _is_music_path(low) or low.endswith(
            ("/music_account.py", "/music_quality.py", "/music_shelf.py", "/music_stream.py")
        ):
            areas.add("music")
            suites.add("playback")
        if low.endswith("/qa/roundtrip.py"):
            suites.add("upgrade")
        if low.startswith("selfhost/qa/listen"):
            areas.update({"fnos", "music"})
            suites.add("playback")
        if low.endswith("/qa/netease_setup.py") or "netease" in low:
            areas.add("music")
            suites.add("playback")
        return _target(areas, suites, "Python service")

    # Android test and Java trees.
    test_rule = _classify_test_path(low)
    if test_rule is not None:
        return test_rule
    java_rule = _classify_android_java(low)
    if java_rule is not None:
        return java_rule

    return _full("uncertain", "unclassified path")


def classify_changes(changes: Iterable[ChangedPath]) -> dict:
    """Classify explicit changed paths without touching Git."""

    events = sorted(
        {(c.kind, c.path) for c in changes},
        key=lambda item: (item[1], item[0]),
    )
    if not events:
        return {
            "full": False,
            "suites": [],
            "reasons": [f"no changes relative to base"],
            "areas": [],
        }

    areas: set[str] = set()
    suites: set[str] = set()
    reasons: list[str] = []
    full_reasons: list[str] = []

    for kind, path in events:
        rule = _classify_path(path)
        if rule.full_tag is not None:
            areas.update(rule.areas)
            label = "full/" + rule.full_tag
            detail = f" ({rule.note})" if rule.note else ""
            full_reasons.append(f"{label}: {kind}: {path}{detail}")
        else:
            areas.update(rule.areas)
            suites.update(rule.suites)
            detail = f" [{rule.note}]" if rule.note else ""
            category = ",".join(rule.areas) or "none"
            suite_text = ",".join(rule.suites) or "none"
            reasons.append(
                f"{kind}: {path} -> {category} -> {suite_text}{detail}"
            )

    if full_reasons:
        # Full verification must retain every existing development gate.
        full_reasons.extend(reasons)
        return {
            "full": True,
            "suites": list(ALL_SUITES),
            "reasons": full_reasons,
            "areas": list(_area_order(areas)),
        }
    return {
        "full": False,
        "suites": list(_suite_order(suites)),
        "reasons": reasons,
        "areas": list(_area_order(areas)),
    }


# ---------------------------------------------------------------------------
# Git inspection (read-only)
# ---------------------------------------------------------------------------


class GitInspectionError(Exception):
    """Raised when the repository/base diff cannot be determined safely."""


def _run_git(cwd: Path, args: Sequence[str], *, check: bool = True) -> subprocess.CompletedProcess:
    try:
        proc = subprocess.run(
            ["git", *args],
            cwd=str(cwd),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=False,
            env={**os.environ, "GIT_OPTIONAL_LOCKS": "0"},
        )
    except (OSError, ValueError) as exc:
        raise GitInspectionError(f"cannot execute git: {exc}") from exc
    if check and proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="replace").strip().splitlines()
        detail = err[-1] if err else f"exit {proc.returncode}"
        raise GitInspectionError(f"git {' '.join(args[:2])} failed: {detail}")
    return proc


def _decode_path(raw: bytes) -> str:
    return raw.decode("utf-8", errors="surrogateescape")


def _parse_name_status(raw: bytes) -> list[ChangedPath]:
    tokens = raw.split(b"\0")
    if tokens and tokens[-1] == b"":
        tokens.pop()
    events: list[ChangedPath] = []
    i = 0
    while i < len(tokens):
        status = tokens[i].decode("ascii", errors="replace")
        i += 1
        if not status:
            raise GitInspectionError("empty git diff status")
        code = status[0]
        if code in {"R", "C"}:
            if i + 1 >= len(tokens):
                raise GitInspectionError(f"truncated rename/copy status {status}")
            old = _decode_path(tokens[i])
            new = _decode_path(tokens[i + 1])
            i += 2
            label = "renamed" if code == "R" else "copied"
            events.append(ChangedPath(old, f"{label}-from"))
            events.append(ChangedPath(new, f"{label}-to"))
        else:
            if i >= len(tokens):
                raise GitInspectionError(f"truncated status {status}")
            path = _decode_path(tokens[i])
            i += 1
            kind = {
                "A": "added",
                "M": "modified",
                "D": "deleted",
                "T": "type-changed",
                "U": "unmerged",
                "X": "unknown",
                "B": "unknown",
            }.get(code, "unknown")
            events.append(ChangedPath(path, kind))
    return events


def _decode_utf8(raw: bytes) -> str:
    return raw.decode("utf-8", errors="surrogateescape").strip()


def git_changes(base: str | None, cwd: Path | None = None) -> list[ChangedPath]:
    """Return every changed path from ``base`` to the working tree.

    The union of commit->worktree, commit->index, index->worktree, and
    untracked-not-ignored files is inspected so staged, unstaged, untracked,
    deleted, copied and renamed paths are all visible.
    """

    root_cwd = Path(cwd) if cwd is not None else Path.cwd()
    if base is None or not str(base).strip():
        raise GitInspectionError("--base <SHA> is required")
    base = str(base).strip()
    if base.startswith("-") or any(ch in base for ch in "\x00\r\n"):
        raise GitInspectionError("invalid --base value")

    top = _run_git(root_cwd, ["rev-parse", "--show-toplevel"])
    root_text = _decode_utf8(top.stdout)
    if not root_text:
        raise GitInspectionError("not inside a Git worktree")
    root = Path(root_text)
    resolved = _run_git(root, ["rev-parse", "--verify", "--quiet", f"{base}^{{commit}}"], check=False)
    if resolved.returncode != 0:
        raise GitInspectionError(f"base revision not found: {base}")

    events: list[ChangedPath] = []
    diff_commands = (
        ["diff", "--name-status", "-z", "-M", "--no-ext-diff", base, "--"],
        ["diff", "--cached", "--name-status", "-z", "-M", "--no-ext-diff", base, "--"],
        ["diff", "--name-status", "-z", "-M", "--no-ext-diff", "--"],
    )
    for cmd in diff_commands:
        proc = _run_git(root, cmd)
        events.extend(_parse_name_status(proc.stdout))

    untracked = _run_git(root, ["ls-files", "--others", "--exclude-standard", "-z"])
    for raw in untracked.stdout.split(b"\0"):
        if raw:
            events.append(ChangedPath(_decode_path(raw), "untracked"))

    # Stable de-duplication; keep all distinct (path, kind) signals.
    unique = sorted({(e.kind, e.path) for e in events}, key=lambda item: (item[1], item[0]))
    return [ChangedPath(path, kind) for kind, path in unique]


def decide(base: str | None, cwd: Path | None = None) -> dict:
    try:
        changes = git_changes(base, cwd)
    except GitInspectionError as exc:
        return {
            "full": True,
            "suites": list(ALL_SUITES),
            "reasons": [f"full/uncertain: {exc}"],
            "areas": ["uncertain"],
        }
    result = classify_changes(changes)
    if changes and not result["reasons"]:
        result["reasons"] = ["no classified changes"]
    return result


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Suggest development verification suites from a Git diff (read-only)."
    )
    parser.add_argument(
        "--base",
        default=None,
        help="mainline base commit/rev; all changes since this revision are inspected",
    )
    args = parser.parse_args(argv)
    result = decide(args.base)
    # ASCII-safe JSON keeps Windows/Unix console encodings identical; parsed
    # JSON yields the original Unicode paths.
    sys.stdout.write(json.dumps(result, ensure_ascii=True, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
