"""Match the Kotlin tests to the methods the Android runner actually executed."""
import json
from pathlib import Path
import re
import sys

groups = {
    "identity": "StartupAndCardsTest",
    "reader": "ReadingLibraryTest RuleSubscriptionTest CoverArtTest ReaderUiTest LegadoPagesTest",
    "pagination": "TypesetterTest ReadingCastTest",
    "performance": "ReadingPerformanceTest ReaderPaintTest",
    "navigation": "NavigationTest PhoneStudioTest PreviewDeskTest",
    "feeds": "RssWorkflowTest",
    "features": "FeatureJourneyTest",
    "interactions": "InteractionRegressionTest MacPairingTest DesktopActionsTest RealtimeSyncTest OpsBridgeTest",
    "tools": "PhoneProofTest DistributionTest FeedAndWidgetTest QuotaProvidersTest QuotaStorageTest MobileShelfTest MusicShelfUiTest MusicSetupTest TrafficDeviceTest ArchiveAndStudioTest",
    "data": "MobileShelfTest#dashboard TrafficDeviceTest#subscriptionSamples",
    "widgets": "ReadingWidgetTest VisualChecks",
    "screenFixtures": "MobileShelfTest#dashboard TrafficDeviceTest#subscriptionSamples",
    "screens": "GalleryTest InterestJourneyTest OpsUiTest",
    "download": "PackageStreamTest",
    "gateway": "GatewayRoundTripTest",
    "startup": "LaunchFixtureTest",
    "camera17": "MusicCameraTest",
    "music17": "MusicShelfUiTest MusicCatalogTest MusicJourneyTest MusicFastStartTest MusicSetupTest",
    "transport17": "PlayerJourneyTest InterestJourneyTest InterestSourcesTest",
    "previousMusic": "MusicUpgradeTest#saveOnFiveTwo",
    "musicCurrent": "MusicUpgradeTest#checkSingleUpdate",
    "musicRestart": "MusicUpgradeTest#checkSecondLaunch",
    "original": "DirectUpgradeTest#saveOnReleasedBuild",
    "direct": "DirectUpgradeTest#verifyAfterSingleInstall",
    "restarted": "DirectUpgradeTest#verifyAfterRestart",
    "prepare": "UpgradePathTest#seed40",
    "capture": "UpgradePathTest#capture40",
    "recover": "UpgradePathTest#repairWithoutBridge",
    "recovered": "UpgradePathTest#persistedRepair",
}
groups["navigation"] += " BeeNavigationTest"
groups["transport17"] += " BeeCountTest BeeJourneyTest BeeVaultTest BeePrivateTest"
groups["transport17"] += " SyncMappingTest"
groups["screens"] += " RssWorkflowTest#readYouInboxOpensFromMaintenanceAndKeepsFlagsExplicit"
# Exercise the same RSS interactions on the existing API 37 device. The synthetic
# preview journey also needs the gallery run, where the emulator exports its screenshots.
groups["feeds"] += " BriefFiguresTest"
groups["screens"] += " RssWorkflowTest#briefRadarShowsWholeIssueAndSeparatesLocalScoresFromConfirmedVotes"
groups["feeds17"] = groups["feeds"]
groups["music17"] += " CloudPlaylistTest"
groups["music17"] += " DesktopActionsTest RealtimeSyncTest"
groups["interactions"] += " GatewayStatusTest"
groups["music17"] += " GatewayStatusTest"
groups["screens"] += " RssWorkflowTest#sourcePreviewStaysReadOnlyAndClosesOnAccountSwitch"
groups["transport17"] += " ReadingPerformanceTest#physicalPageKeysRespectFocusDirectionLongPressAndBoundaries"
groups["transport17"] += " ReadingPerformanceTest#realAudioTransportStaysInTheFooterAndDisappearsWhenDisabled"
groups["transport17"] += " ReadingPerformanceTest#previewOnTheRealPageThenResetCancelAndSaveOnlyThisBook"
groups["transport17"] += " ReadingPerformanceTest#keepReadingDuringEditionDiscoveryThenAlignTheNewCurrentChapter"
groups["transport17"] += " ReadingPerformanceTest#compactEditionPickerKeepsMatchAndActionsAtReducedHeight"
groups["transport17"] += " LanExchangeTest"
groups["transport17"] += " RepoTopicTest"
groups["tools"] += " RepoTopicTest"

# Check the job log set as well as each method. Removing a whole invocation
# from the shell script must not turn an unexecuted group into a passing run.
suites = {
    "reader": {"identity", "reader", "pagination", "performance", "feeds", "features"},
    "workspace": {"identity", "navigation", "tools", "data", "widgets", "interactions",
                  "screenFixtures", "screens"},
    "upgrade": {"download", "identity", "gateway", "prepare", "capture", "recover", "recovered",
                "original", "direct", "restarted"},
    "startup": {"startup"},
    "previews": {"original", "direct", "restarted"},
    "music17": {"identity", "camera17", "music17", "feeds17", "transport17", "previousMusic", "musicCurrent", "musicRestart"},
}
if set().union(*suites.values()) != set(groups):
    raise SystemExit("Assign each group to an emulator suite")

# These private historical installations are never shared with a hosted runner.
manual = {
    "ReaderMigrationTest#originalStateSurvivesInPlaceInstall",
    "LegacyShelfCapture#snapshotLastId",
    "UpgradePathTest#persisted40",
    "UpgradePathTest#bridge41",
    "UpgradePathTest#skippedBridge503",
    "UpgradePathTest#final50",
}

base = Path("app/src/androidTest/java/site/litzs/pulse")
found = set()
packages = {}
for path in base.rglob("*.kt"):
    content = path.read_text(encoding="utf-8")
    methods = re.findall(r"@Test\s+(?:@\S+\s+)*fun\s+(\w+)\s*\(", content)
    if len(methods) != len(re.findall(r"@Test\b", content)):
        raise SystemExit(f"Check manual or parameterized cases in {path.name}")
    if methods:
        package = re.search(r"^package\s+(site\.litzs\.pulse(?:\.\w+)*)\s*$", content, re.M)
        if not package or path.stem in packages:
            raise SystemExit(f"Missing package or duplicate test class in {path.name}")
        packages[path.stem] = package[1]
    found.update(f"{path.stem}#{method}" for method in methods)

def selected(name):
    tests = set()
    for key in groups[name].split():
        matches = {s for s in found if s == key or s.startswith(key+"#")}
        if not matches:
            raise SystemExit("No tests matched " + key)
        tests.update(matches)
    return tests

hosted = set().union(*(selected(group) for group in groups))
if found != hosted | manual or hosted & manual:
    raise SystemExit(f"Unregistered or conflicting tests: {sorted((found ^ (hosted | manual)) | (hosted & manual))}")

# Keep all smaller plans downstream of full coverage. A focus or preview
# selector cannot register a method or replace a missing full-suite group.
full_suites = set(suites) - {"previews"}
focus = {
    "focus_home": """
        NavigationTest
        FeatureJourneyTest#activityCardAndCollection
        FeatureJourneyTest#settingsAndDiagnosticsAreReachable
        ReadingPerformanceTest#homeBookContinuesOnlyTheDisplayedPublicBookAndKeepsShelfAccess
    """,
    "focus_reader": """
        LegadoPagesTest
        TypesetterTest#epubCrossingContinuity
        ReaderUiTest#pdfToolbarSearchVisitSecondPageAndExtract
        FeatureJourneyTest#shelfDetailsManagementAndSectionSelection
        RuleSubscriptionTest#subscribedBookThroughSearchShelfOfflineAndRecheck
        ReadingPerformanceTest#physicalPageKeysRespectFocusDirectionLongPressAndBoundaries
        ReadingPerformanceTest#previewOnTheRealPageThenResetCancelAndSaveOnlyThisBook
        ReadingPerformanceTest#realAudioTransportStaysInTheFooterAndDisappearsWhenDisabled
        ReadingPerformanceTest#compactEditionPickerKeepsMatchAndActionsAtReducedHeight
    """,
    "focus_rss": """
        BriefFiguresTest
        RssWorkflowTest#readYouInboxOpensFromMaintenanceAndKeepsFlagsExplicit
        RssWorkflowTest#readYouOfflineEditsSurviveReopenAndNeverLeakIntoAnotherAccount
        RssWorkflowTest#readYouReadStarChainPersistsRetriesReversesAndIgnoresStaleResponses
        RssWorkflowTest#sourcePreviewStaysReadOnlyAndClosesOnAccountSwitch
        RssWorkflowTest#disablingRssStopsPeriodicWorkAndKeepsTheChosenTab
        RssWorkflowTest#briefRadarShowsWholeIssueAndSeparatesLocalScoresFromConfirmedVotes
        RssWorkflowTest#homeVideoOpensExactReaderEntryAndRejectsMismatchedTargets
        RssWorkflowTest#articleWidgetRealHostCollectionClicksRowsReordersSwitchesAndStops
    """,
    "focus_music": """
        MusicJourneyTest#unpairedHomeReachesNasWithoutMediaPermissionAndKeepsImportsInManagement
        MusicJourneyTest#homeSearchUsesTheFixedThreeSourcesAndShowsSingleSourceFailure
        CloudPlaylistTest#refreshKeepsLastCompletePlaylistAcrossAPartialFailureAndCoalescesRequests
        MusicShelfUiTest#restoredQueueSeeksBeforePlaybackWithoutStartingAService
        PlayerJourneyTest#homeMiniPlayerControlsTheLiveOccurrenceAndHidesSongDetails
        PlayerJourneyTest#queueSearchPlaysTheSecondOccurrenceWithoutReplacingTheOtherSongs
        PlayerJourneyTest#pullingTheQueueFromLyricsPreservesManualBrowsingWhenCancelledAndOnReturn
        PlayerJourneyTest#sixRealFormatsReachTheDecoderAndSeekWithoutReusingPreviousMetadata
    """,
    "focus_workspace": """
        RepoTopicTest
        InterestJourneyTest
        BeeNavigationTest
        BeeCountTest#previewIsReadOnlyDoubleConfirmSubmitsOnce
        DesktopActionsTest#selectedActionsNeverToggleBlindlyOrReplayAfterFailure
        OpsUiTest#overviewShowsHealthAndUnknownsThenTrendHistoryAndRefresh
        QuotaStorageTest#deviceFacesRenderActionHeaderCompactAt250x110WithoutOverlap
        InteractionRegressionTest#anotherCardCanBeStartedWithoutEditingTheFirstOne
        VisualChecks#ownedCardsBindAndConfigureIndependently
    """,
}
for name, selectors in focus.items():
    if name in suites or name in groups or not selectors.strip():
        raise SystemExit(f"Empty or conflicting focus group: {name}")
    groups[name] = selectors
    if not selected(name) <= hosted:
        raise SystemExit(f"{name} can select only registered hosted methods")
    suites[name] = {"identity", name}


def owners():
    # Report every full suite touching a test class, including partial coverage.
    # A focus is interchangeable only if its own group covers the whole class.
    # The common identity seed alone never qualifies a focus as an owner.
    by_class = {}
    for method in hosted:
        by_class.setdefault(method.split("#", 1)[0], set()).add(method)
    result = {name: [] for name in by_class}
    for suite in sorted(full_suites):
        methods = set().union(*(selected(group) for group in suites[suite]))
        for name, tests in by_class.items():
            if tests & methods:
                result[name].append(suite)
    for suite in sorted(focus):
        methods = selected(suite)
        for name, tests in by_class.items():
            if tests <= methods:
                result[name].append(suite)
    return result


if sys.argv[1:2] == ["preview"]:
    sys.argv.pop(1)
    groups = {
        "identity": groups["identity"],
        "screenFixtures": groups["screenFixtures"],
        "previewGallery": "GalleryTest#renderGallery",
        "previewReader": "ReadingPerformanceTest#previewOnTheRealPageThenResetCancelAndSaveOnlyThisBook",
    }
    gallery = {"identity", "screenFixtures", "previewGallery"}
    suites = {
        "preview-workspace": gallery,
        "preview-music": gallery,
        "preview-reader": {"identity", "previewReader"},
        "preview-all": gallery | {"previewReader"},
    }
    if not all(selected(group) <= hosted for group in groups):
        raise SystemExit("A preview can select only registered hosted methods")


def verify_switches(reports):
    chain = (reports/"installed.txt").read_text(encoding="ascii").splitlines()
    lanes = ("music", "reader", "interests", "rss")
    pairs = {(a, b) for a in lanes for b in lanes if a != b}
    if len(chain) != 13 or set(zip(chain, chain[1:])) != pairs:
        raise SystemExit("The installed path must exercise all 12 directed preview switches")
    print("Four previews, all 12 directed switches verified in place.")


def verify_log(group, log):
    expected = selected(group)
    results = []
    data = Path(log).read_text(encoding="utf-8", errors="replace")
    # An instrumentation success exit can hide a missing class, an assumption
    # failure or a method which AndroidJUnitRunner never discovered.
    fields = {}
    for line in data.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, _, value = line.removeprefix("INSTRUMENTATION_STATUS: ").partition("=")
            fields[key] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code = int(line.split(": ",1)[1])
            if code < 0:
                raise SystemExit(f"{group} reported a skipped or failed test")
            if code == 0 and "test" in fields:
                results.append(fields["class"].split(".")[-1] + "#" + fields["test"])
            fields.clear()
    if sorted(results) != sorted(expected):
        raise SystemExit(f"{group}: expected {len(expected)}, ran {len(results)}, differences {sorted(expected ^ set(results))}")


if len(sys.argv) == 1:
    print(f"Hosted device methods: {len(hosted)}. Historical-only methods: {len(manual)}.")
elif sys.argv[1] == "groups":
    print(" ".join(groups))
elif sys.argv[1] == "owners":
    print(json.dumps(owners(), sort_keys=True))
elif sys.argv[1] == "verify-switches":
    verify_switches(Path(sys.argv[2]))
elif sys.argv[1] == "complete":
    suite, path = sys.argv[2:]
    reports = Path(path)
    planned = suites[suite]
    actual = {p.stem for p in reports.glob("*.log") if p.stat().st_size}
    if actual != planned:
        raise SystemExit(f"{suite}: missing or unexpected logs: {sorted(planned ^ actual)}")
    if suite in focus:
        for group in planned:
            verify_log(group, reports / f"{group}.log")
    if suite == "previews":
        verify_switches(reports)
    if suite == "startup":
        launches = (reports/"launches.txt").read_text(encoding="utf-8").splitlines()
        if len(launches) != 32 or sum(".OPEN_READING" in s for s in launches) != 2:
            raise SystemExit("Expected 32 launches including two direct reading launches")
    verified = set().union(*(selected(name) for name in planned))
    print(f"{suite} verified {len(verified)} distinct test methods in {len(planned)} groups.")
elif sys.argv[1] == "verify":
    verify_log(*sys.argv[2:])
else:
    print(",".join(packages[name.split("#", 1)[0]]+"."+name for name in groups[sys.argv[1]].split()))
