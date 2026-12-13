"""Register every instrumentation class. Never silently lose coverage to a rename."""
from pathlib import Path
import sys

groups = {
    "identity": "StartupAndCardsTest",
    "reader": "ReadingLibraryTest RuleSubscriptionTest CoverArtTest ReaderUiTest LegadoPagesTest",
    "pagination": "TypesetterTest",
    "navigation": "NavigationTest PhoneStudioTest",
    "features": "FeatureJourneyTest",
    "tools": "PhoneProofTest ExampleInstrumentedTest FeedAndWidgetTest QuotaProvidersTest QuotaStorageTest MobileShelfTest MusicShelfUiTest TrafficDeviceTest ArchiveAndStudioTest",
    "widgets": "MobileShelfTest#dashboard TrafficDeviceTest#subscriptionSamples ReadingWidgetTest VisualChecks",
    "screens": "MobileShelfTest#dashboard TrafficDeviceTest#subscriptionSamples GalleryTest",
    "download": "PackageStreamTest",
    "gateway": "GatewayRoundTripTest",
    "startup": "LaunchFixtureTest",
    "prepare": "UpgradePathTest#seed40",
    "capture": "UpgradePathTest#capture40",
    "recover": "UpgradePathTest#repairWithoutBridge",
    "recovered": "UpgradePathTest#persistedRepair",
}
# These two exercises require a private historical installation. The migration and book
# scenarios above cover the public contracts using only synthetic state.
manual = {"ReaderMigrationTest", "LegacyShelfCapture"}
base=Path("app/src/androidTest/java/site/litzs/pulse")
found={p.stem for p in base.rglob("*.kt") if "@Test" in p.read_text()}
registered={item.partition("#")[0] for items in groups.values() for item in items.split()} | manual
if found != registered:
    raise SystemExit("Unregistered or missing test classes: "+str(sorted(found ^ registered)))
if len(sys.argv)==1:
    print(f"Hosted test classes: {len(found-manual)}. Historical-only fixtures: {len(manual)}.")
elif sys.argv[1]=="groups":
    print(" ".join(groups))
else:
    print(",".join("site.litzs.pulse."+name for name in groups[sys.argv[1]].split()))
