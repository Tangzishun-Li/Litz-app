"""Checked Android version codes and pinned *public* predecessor APKs."""
from pathlib import Path
import re
import sys

# version -> (versionCode, upgrade from, SHA-256 of that earlier signed APK)
# Add a stable line only once, before opening the release PR. Private signing
# material and any phone state are deliberately outside this checkout.
STABLE = {
    "5.2":   (34, "5.1.10", "8a12cb1992ed9e40866e8f3b5e89e31649554e39db9263bf4ff58e62f6b8d914"),
    "5.2.1": (35, "5.2",    "e555393e7df0278bb5d9e6501e08650a68c2f1fa6ecb9c98bddbd6e7d62b354b"),
    "5.2.2": (36, "5.2.1",  "b173ea9272cf61d9ffa78319b6fdfa7bfc43849d76843e9f47de96f65f33ec7c"),
    "5.2.3": (37, "5.2.2",  "196fdc2e227fb71a8d351c828010abf0db99b6e2e17ff3a86716012913040710"),
    "5.3.0": (39, "5.2.3",  "c9303326eddea685dccd5b0d8050e2792605aae02d4f46a80fa43f649ca628e1"),
    "5.3.1": (40, "5.3.0",  "bd52285fb2282eb335ee4efc74db381e10890cb8f7c35ab2734f42cc75027da3"),
    "5.3.2": (41, "5.3.1",  "459f524530cb41bbdd9f7b2f280014f32cb0769f1e54d703fad5aab2237a5229"),
    "5.3.3": (42, "5.3.2",  "9bc89d8474425a80c9a1012fb00b33effc4f9246fe187b234431c661c96d3d3c"),
    "5.3.4": (43, "5.3.3",  "6d2ab40664d18595f8da18bbe122476b49d3f9fbd551a7fb08fbc27bfc37700a"),
    "5.3.5": (44, "5.3.4",  "3c398eca7ff1982abbfd876fe17f3c20c3235b82c4a254d49322b812f2831695"),
    "5.3.6": (45, "5.3.5",  "72610ca168153f16e05a73f9c0be1b786af06dc4c898f31eeaae529b8c01a228"),
    "5.3.8": (47, "5.3.6",  "9448987e4c2a765c95898e30036cad60382d48617cd4a1fb5daac8194cf69d75"),
    "5.3.9": (48, "5.3.8",  "66095957c59638f34caf32a0fb94f15e4be43b40f3e34e485aaf5ac0c0bcd989"),
    "5.3.10": (49, "5.3.9",  "382c564d7ad87365c582737b20be9fa021b38833bbb72090619457fd54ca1ad1"),
    "5.3.11": (50, "5.3.10", "c09776b8259a7e1878e1230365fc7dd07bbfb7df005c743bbf98fc75b3840540"),
    "5.3.12": (51, "5.3.11", "e347c1cb5a6498839d337a51c5bfdccf25a667a57fd5172e2f437f508cab2823"),
    "5.3.13": (52, "5.3.12", "3f50cc3ddd773aa324495823669c11b99b2421d0501882978d9399ddeb417cf0"),
    "5.3.14": (54, "5.3.13", "61a83cc85f1dc3d878b8f8568bb31fa82e08c8c4918c10e43f99db3b1bbccf04"),
    "5.4.0":  (55, "5.3.14", "d52b3051f970ada586986165355240fe507a6615c8cde99fd7800e20507e319b"),
    "5.4.1":  (56, "5.4.0", "32d4bd6e385e8b9ab2a8a29a080c324836d5cdd6cb5ee57c6bfeb932c0105ce5"),
    "5.4.2":  (57, "5.4.1", "c761c32f3a40443af2d8135b0c311cd2be5cb094e7da24f2f8c3e32eca65de1e"),
    "5.4.3":  (58, "5.4.2", "19f952f664abb2747b92c9b43fec7dafcfb0a32638cd4f626d320dadf690e20d"),
}
# 5.3.7 was signed for local testing only. Never fetch it as a public upgrade source.
TRIALS = {
    "5.3.7": (46, "5.3.6",  "9448987e4c2a765c95898e30036cad60382d48617cd4a1fb5daac8194cf69d75"),
}
PREVIEWS = {f"5.2.4-{module}": (38, *STABLE["5.3.0"][1:])
            for module in ("music", "reader", "interests", "rss")}


# Integrated previews install over the last stable APK and do not advance Latest.
INTEGRATED = {
    "5.3.14-preview.1": (53, "5.3.13", "61a83cc85f1dc3d878b8f8568bb31fa82e08c8c4918c10e43f99db3b1bbccf04"),
}


def version_row(version, code):
    row = STABLE.get(version) or PREVIEWS.get(version) or INTEGRATED.get(version) or TRIALS.get(version)
    if not row or str(row[0]) != str(code):
        raise ValueError("Unexpected release name or versionCode. Check release_history.py")
    return row


# A preview's normal history row pins its predecessor, not the preview APK.
SIGNED_PREVIEWS = {
    "5.3.14-preview.1": "fa3023125187c9d9644c9110538c7831dcdbbdb26d664fcd3836c8125d5308a2",
}


def integrated_prior(version, code):
    target = version_row(version, code)
    name = version + "-preview.1"
    digest = SIGNED_PREVIEWS.get(name, "")
    source = INTEGRATED.get(name)
    if (version not in STABLE or not source or source[0] >= target[0] or
            source[1:] != target[1:] or not re.fullmatch("[0-9a-f]{64}", digest) or digest == source[2]):
        raise ValueError("Missing signed integrated preview for this release")
    return name, digest


def apk_identity(first_line):
    match = re.match(r"package: name='site\.litzs\.pulse' versionCode='(\d+)' versionName='([^']+)'", first_line)
    if not match:
        raise ValueError("Unexpected app identity")
    version_row(match[2], match[1])
    return match[2], int(match[1])


def check_apk(first_line):
    return version_row(*apk_identity(first_line))


def preview_target(first_line):
    version, code = apk_identity(first_line)
    # The registered latest stable APK determines the train, including minor updates.
    if (version != next(reversed(STABLE)) or not re.fullmatch(r"5\.\d+\.\d+", version)
            or code <= max(row[0] for row in PREVIEWS.values())):
        raise ValueError("The preview matrix requires the current registered stable build")
    return version, code


def check_history():
    last = None
    for version, (code, predecessor, digest) in STABLE.items():
        if not re.fullmatch(r"5\.\d+(?:\.\d+)?", version) or not re.fullmatch("[0-9a-f]{64}", digest):
            raise ValueError("Invalid stable version or digest")
        if last and (last != predecessor or code <= STABLE[last][0] or
                     tuple(map(int, version.split("."))) <= tuple(map(int, last.split(".")))):
            raise ValueError("Broken stable upgrade chain")
        last = version
    if set(STABLE) & set(PREVIEWS) or {r[0] for r in STABLE.values()} & {r[0] for r in PREVIEWS.values()}:
        raise ValueError("Preview conflicts with stable channel")
    public = {**STABLE, **PREVIEWS}
    for version, (code, predecessor, digest) in INTEGRATED.items():
        if (not re.fullmatch(r"5[.]3[.][0-9]+-preview[.][1-9][0-9]*", version)
                or predecessor not in STABLE or STABLE[predecessor][0] >= code
                or not re.fullmatch("[0-9a-f]{64}", digest)
                or code in {row[0] for row in public.values()}):
            raise ValueError("Invalid integrated preview or public predecessor")
        public[version] = (code, predecessor, digest)
    for version, (code, predecessor, digest) in TRIALS.items():
        if (version in public or code in {r[0] for r in public.values()} or
                predecessor not in STABLE or not any(
                    STABLE[predecessor][0] < code < release_code and (source, sha) == (predecessor, digest)
                    for release_code, source, sha in STABLE.values())):
            raise ValueError("Invalid local trial identity or public predecessor")


if __name__ == "__main__":
    check_history()
    command, *args = sys.argv[1:]
    if command == "apk":
        path, = args
        check_apk(Path(path).read_text(encoding="utf-8").splitlines()[0])
    elif command == "preview-target":
        path, = args
        print(*preview_target(Path(path).read_text(encoding="utf-8").splitlines()[0]))
    elif command == "prior":
        print(*version_row(*args)[1:])
    elif command == "integrated-prior":
        print(*integrated_prior(*args))
    else:
        raise SystemExit("Expected apk, preview-target, prior or integrated-prior")
