#!/usr/bin/env python3
"""Four-brand release checks (FOUR-BRAND-FEATURE-PARITY, BP3). Standard library only.

Subcommands
  selftest      .github/brand-release.json is well formed and agrees with verify-rc-apk.sh and app/build.gradle.kts.
  verify-set    One APK set for all four brands: package, version, source commit, signer (release or debug mode).
  verify-brand  The same per-APK checks for one brand's APKs (single-brand tag builds and release candidates).
  check-tags    The four release tags for a version are either all absent or all on one commit (local git).
  plan          Print the four tag names, release names and asset names for a version (used by the workflow).
  post-release  Download the four PUBLISHED releases by explicit tag names and verify them as one release set.
                --dry-run prints what would be fetched without any network access; --from-dir verifies files
                already on disk laid out as <dir>/<tag>/<asset>.

Release mode (the default) accepts an APK only if:
  - aapt2 reports the brand's package and exactly the expected versionName/versionCode;
  - apksigner verifies it, it has exactly one signer, that signer is not an Android Debug certificate, and its
    SHA-256 equals the brand's pinned production certificate;
  - assets/owntv-build-info.json names the same brand, package, version, buildType "release" and the commit;
and the set is accepted only if all four brands are present and share one versionName, versionCode and commit.

Debug mode (--mode debug) is for local testing only: it skips the certificate pins and accepts the Android Debug
certificate and the isolated test package suffix (.tutorialtest). Its result never qualifies an APK for release.

Exit codes: 0 pass, 1 verification failed, 2 usage or environment error.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
CONFIG_PATH = ROOT / ".github" / "brand-release.json"
BUILD_INFO_ASSET = "assets/owntv-build-info.json"
TEST_PACKAGE_SUFFIX = ".tutorialtest"
VERSION_RE = re.compile(r"^(0|[1-9][0-9]*)\.([0-9]|[1-9][0-9])\.([0-9]|[1-9][0-9])$")
SHA_RE = re.compile(r"^[0-9a-f]{40}$")


class Failure(Exception):
    """A verification failure (exit 1)."""


class UsageError(Exception):
    """Bad arguments or a missing tool (exit 2)."""


# ---------------------------------------------------------------------------------------------- configuration

def load_config(path: Path = CONFIG_PATH) -> dict:
    try:
        cfg = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as e:
        raise UsageError(f"cannot read {path}: {e}")
    problems = []
    brands = cfg.get("brands")
    if brands != ["goat", "allaccess", "fivestar", "supreme"]:
        problems.append(f"brands must be goat, allaccess, fivestar, supreme (got {brands})")
    ident = cfg.get("identity", {})
    for b in brands or []:
        i = ident.get(b)
        if not isinstance(i, dict):
            problems.append(f"identity.{b} missing")
            continue
        for key in ("package", "tagPrefix", "assetPrefix", "releaseName", "certSha256"):
            if not isinstance(i.get(key), str) or not i[key]:
                problems.append(f"identity.{b}.{key} missing")
        if not re.fullmatch(r"[0-9a-f]{64}", i.get("certSha256", "")):
            problems.append(f"identity.{b}.certSha256 is not a 64-character lowercase hex SHA-256")
    for key in ("package", "tagPrefix", "assetPrefix"):
        values = [ident.get(b, {}).get(key) for b in brands or []]
        if len(set(values)) != len(values):
            problems.append(f"identity.*.{key} values must be distinct")
    if cfg.get("latestBrand") not in (brands or []):
        problems.append("latestBrand must be one of the brands")
    if not re.fullmatch(r"[\w.-]+/[\w.-]+", cfg.get("repo", "")):
        problems.append("repo must be owner/name")
    if problems:
        raise UsageError("brand-release.json is invalid:\n  - " + "\n  - ".join(problems))
    return cfg


def version_code_for(name: str) -> int:
    m = VERSION_RE.match(name)
    if not m:
        raise UsageError(f"version '{name}' must be X.Y.Z with Y and Z in 0..99")
    a, b, c = (int(x) for x in m.groups())
    return a * 10000 + b * 100 + c


def check_version_pair(name: str | None, code: str | int | None) -> tuple[str | None, int | None]:
    if name is None and code is None:
        return None, None
    if name is None or code is None:
        raise UsageError("give both --version-name and --version-code, or neither")
    expected = version_code_for(name)
    try:
        code_i = int(code)
    except ValueError:
        raise UsageError(f"version code '{code}' is not an integer")
    if code_i != expected:
        raise UsageError(f"version code {code_i} does not match {name} (expected {expected})")
    return name, code_i


# ---------------------------------------------------------------------------------------------- tools

def find_build_tools(explicit: str | None) -> Path:
    candidates = []
    if explicit:
        candidates.append(Path(explicit))
    if os.environ.get("BT"):
        candidates.append(Path(os.environ["BT"]))
    sdk_roots = [os.environ.get(k) for k in ("ANDROID_HOME", "ANDROID_SDK_ROOT")]
    lp = ROOT / "local.properties"
    if lp.is_file():
        for line in lp.read_text(encoding="utf-8", errors="replace").splitlines():
            if line.startswith("sdk.dir="):
                sdk_roots.append(line.split("=", 1)[1].replace("\\:", ":").replace("\\\\", "\\"))
    for root in filter(None, sdk_roots):
        bt = Path(root) / "build-tools"
        if bt.is_dir():
            versions = sorted((p for p in bt.iterdir() if p.is_dir()), key=lambda p: [int(x) if x.isdigit() else 0 for x in re.split(r"[.-]", p.name)])
            candidates.extend(reversed(versions))
    for c in candidates:
        if tool_path(c, "aapt2") and tool_path(c, "apksigner"):
            return c
    raise UsageError("Android build-tools with aapt2 and apksigner not found: pass --build-tools or set BT / ANDROID_HOME")


def tool_path(bt: Path, name: str) -> Path | None:
    for suffix in ("", ".exe", ".bat"):
        p = bt / (name + suffix)
        if p.is_file():
            return p
    return None


def run_tool(args: list) -> tuple[int, str]:
    proc = subprocess.run([str(a) for a in args], capture_output=True, text=True, errors="replace")
    return proc.returncode, (proc.stdout + proc.stderr).replace("\r", "")


# ---------------------------------------------------------------------------------------------- APK inspection

def inspect_apk(apk: Path, bt: Path) -> dict:
    info: dict = {"path": str(apk), "sha256": sha256_file(apk)}
    rc, out = run_tool([tool_path(bt, "aapt2"), "dump", "badging", apk])
    first = out.splitlines()[0] if out else ""
    m = re.search(r"package: name='([^']*)' versionCode='([^']*)' versionName='([^']*)'", first)
    if rc != 0 or not m:
        info["badgingError"] = first or f"aapt2 exit {rc}"
    else:
        info["package"], info["versionCode"], info["versionName"] = m.group(1), m.group(2), m.group(3)
    rc, out = run_tool([tool_path(bt, "apksigner"), "verify", "--print-certs", apk])
    info["signatureVerified"] = rc == 0
    if rc != 0:
        info["signatureError"] = " ".join(out.split())[:300]
    info["signerDNs"] = re.findall(r"^Signer #\d+ certificate DN: (.*)$", out, re.M)
    info["signerSha256"] = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", out, re.M)
    try:
        with zipfile.ZipFile(apk) as z:
            info["buildInfo"] = json.loads(z.read(BUILD_INFO_ASSET).decode("utf-8"))
    except KeyError:
        info["buildInfo"] = None
    except (zipfile.BadZipFile, ValueError) as e:
        info["buildInfo"] = {"error": str(e)}
    return info


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def check_apk(info: dict, brand: str, ident: dict, mode: str, version_name, version_code,
              commit, allow_missing_build_info: bool) -> list[str]:
    """Returns the problems found for one APK (empty = pass)."""
    p = []
    pkg = ident["package"]
    if "badgingError" in info:
        return [f"aapt2 could not read the APK: {info['badgingError']}"]
    allowed_pkgs = {pkg} if mode == "release" else {pkg, pkg + TEST_PACKAGE_SUFFIX}
    if info["package"] not in allowed_pkgs:
        p.append(f"package {info['package']} is not {pkg} ({brand})")
    if version_name is not None:
        if info["versionName"] != version_name:
            p.append(f"versionName {info['versionName']} != {version_name}")
        if info["versionCode"] != str(version_code):
            p.append(f"versionCode {info['versionCode']} != {version_code}")
    # Signing identity.
    if not info["signatureVerified"]:
        p.append(f"apksigner verification failed (unsigned or invalid signature): {info.get('signatureError', '')}")
    else:
        n = len(info["signerSha256"])
        if n != 1:
            p.append(f"{n} signers; expected exactly 1")
        debug_signed = any("CN=Android Debug" in dn for dn in info["signerDNs"])
        if mode == "release":
            if debug_signed:
                p.append("debug-signed (CN=Android Debug); a release APK must carry the production certificate")
            if n == 1 and info["signerSha256"][0] != ident["certSha256"]:
                p.append(f"signer {info['signerSha256'][0]} is not the {brand} production pin {ident['certSha256']}")
    # Build provenance.
    bi = info.get("buildInfo")
    if bi is None:
        if not allow_missing_build_info:
            p.append(f"{BUILD_INFO_ASSET} missing (APK predates BP3 or was not built by this build script)")
    elif "error" in bi:
        p.append(f"{BUILD_INFO_ASSET} unreadable: {bi['error']}")
    else:
        if bi.get("brand") != brand:
            p.append(f"build-info brand {bi.get('brand')} != {brand}")
        if bi.get("applicationId") != info["package"]:
            p.append(f"build-info applicationId {bi.get('applicationId')} != package {info['package']}")
        if bi.get("versionName") != info["versionName"] or str(bi.get("versionCode")) != info["versionCode"]:
            p.append(f"build-info version {bi.get('versionName')} ({bi.get('versionCode')}) != manifest {info['versionName']} ({info['versionCode']})")
        sha = str(bi.get("commit", ""))
        if mode == "release":
            if bi.get("buildType") != "release":
                p.append(f"build-info buildType {bi.get('buildType')} != release")
            if bi.get("releaseGate") is not True:
                p.append("build-info says the brand feature release gate was not on for this build")
            if not SHA_RE.match(sha):
                p.append(f"build-info commit '{sha}' is not a full commit SHA")
        if commit and sha != commit:
            p.append(f"build-info commit {sha} != expected {commit}")
    return p


def verify_set(apks: dict[str, list[Path]], cfg: dict, bt: Path, mode: str, version_name, version_code,
               commit, allow_missing_build_info: bool, report: list) -> list[str]:
    """Verifies a four-brand set. apks maps brand -> list of APK paths. Returns set-level problems."""
    problems = []
    missing = [b for b in cfg["brands"] if not apks.get(b)]
    if missing:
        problems.append("incomplete brand set; missing: " + ", ".join(missing))
    versions, commits = set(), set()
    for brand in cfg["brands"]:
        for apk in apks.get(brand, []):
            if not apk.is_file():
                problems.append(f"{brand}: {apk} does not exist")
                continue
            info = inspect_apk(apk, bt)
            errs = check_apk(info, brand, cfg["identity"][brand], mode, version_name, version_code, commit,
                             allow_missing_build_info)
            info["brand"], info["problems"] = brand, errs
            report.append(info)
            status = "PASS" if not errs else "FAIL"
            signer = info["signerSha256"][0][:12] + "..." if info.get("signerSha256") else "-"
            bi = info.get("buildInfo") or {}
            print(f"[{status}] {brand:9} {apk.name}: {info.get('package')} {info.get('versionName')} ({info.get('versionCode')}) "
                  f"signer {signer} commit {str(bi.get('commit', 'n/a'))[:12]}")
            for e in errs:
                print(f"         - {e}")
                problems.append(f"{brand}: {apk.name}: {e}")
            if "versionName" in info:
                versions.add((info["versionName"], info["versionCode"]))
            if bi.get("commit"):
                commits.add(bi["commit"])
    if len(versions) > 1:
        problems.append("brands disagree on version: " + ", ".join(f"{n} ({c})" for n, c in sorted(versions)))
    if len(commits) > 1:
        problems.append("brands were built from different commits: " + ", ".join(sorted(commits)))
    return problems


# ---------------------------------------------------------------------------------------------- tags and plans

def tags_for(cfg: dict, version_name: str) -> dict[str, str]:
    return {b: cfg["identity"][b]["tagPrefix"] + version_name for b in cfg["brands"]}


def assets_for(cfg: dict, brand: str, version_name: str) -> list[str]:
    a = cfg["identity"][brand]["assetPrefix"]
    # The three names every production release has carried since 4.4.x (see android.yml "Name the APK").
    return [f"{a}.apk", f"{a}-v{version_name}.apk", f"{a}-x86_64-v{version_name}.apk"]


def git_tag_commit(tag: str) -> str | None:
    proc = subprocess.run(["git", "-C", str(ROOT), "rev-parse", "-q", "--verify", f"refs/tags/{tag}^{{commit}}"],
                          capture_output=True, text=True)
    out = proc.stdout.strip()
    return out if proc.returncode == 0 and SHA_RE.match(out) else None


def check_tag_set(tag_commits: dict[str, str | None], commit: str | None, allow_absent: bool) -> tuple[list[str], str]:
    present = {t: c for t, c in tag_commits.items() if c}
    if not present:
        return ([] if allow_absent else ["none of the four release tags exist"]), "absent"
    problems = []
    if len(present) != len(tag_commits):
        problems.append("incomplete tag set: missing " + ", ".join(t for t in tag_commits if not tag_commits[t])
                        + " (a release needs all four tags on one commit)")
    if len(set(present.values())) > 1:
        problems.append("tags point to different commits: " + ", ".join(f"{t}={c[:12]}" for t, c in present.items()))
    if commit and any(c != commit for c in present.values()):
        problems.append(f"tags do not point to the release commit {commit}")
    return problems, ("complete" if not problems else "invalid")


# ---------------------------------------------------------------------------------------------- GitHub (post-release)

def gh_get(url: str, token: str | None, accept: str = "application/vnd.github+json") -> bytes:
    # Unredirected: asset downloads redirect to a pre-signed storage URL, which must not receive the token
    # (it also rejects a second Authorization header).
    req = urllib.request.Request(url, headers={"Accept": accept, "User-Agent": "brand-release-check",
                                               "X-GitHub-Api-Version": "2022-11-28"})
    if token:
        req.add_unredirected_header("Authorization", f"Bearer {token}")
    with urllib.request.urlopen(req, timeout=120) as r:
        return r.read()


def parse_release_tags(cfg: dict, tags_arg: str) -> tuple[str, dict[str, str]]:
    tags = [t.strip() for t in tags_arg.split(",") if t.strip()]
    by_brand: dict[str, str] = {}
    versions = set()
    # Longest prefix first, so "allaccess-v" is not mistaken for goat's "v".
    prefixes = sorted(((cfg["identity"][b]["tagPrefix"], b) for b in cfg["brands"]), key=lambda x: -len(x[0]))
    for t in tags:
        for prefix, b in prefixes:
            if t.startswith(prefix) and VERSION_RE.match(t[len(prefix):]):
                if b in by_brand:
                    raise UsageError(f"two tags for {b}: {by_brand[b]} and {t}")
                by_brand[b] = t
                versions.add(t[len(prefix):])
                break
        else:
            raise UsageError(f"'{t}' is not a release tag of any brand (expected v, allaccess-v, 5star-v or supreme-v + X.Y.Z)")
    missing = [b for b in cfg["brands"] if b not in by_brand]
    if missing:
        raise UsageError("--tags must name exactly one tag per brand; missing: " + ", ".join(missing))
    if len(versions) != 1:
        raise UsageError("the four tags must carry the same version: " + ", ".join(tags))
    return versions.pop(), by_brand


def post_release(args, cfg: dict) -> int:
    version, tags = parse_release_tags(cfg, args.tags)
    version_code = version_code_for(version)
    repo = args.repo or cfg["repo"]
    token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
    print(f"Release set {version} ({version_code}) in {repo}: " + ", ".join(tags[b] for b in cfg["brands"]))
    if args.dry_run:
        for b in cfg["brands"]:
            print(f"  would GET https://api.github.com/repos/{repo}/releases/tags/{tags[b]}")
            print(f"  would GET https://api.github.com/repos/{repo}/git/ref/tags/{tags[b]}")
            for a in assets_for(cfg, b, version):
                print(f"  would download {tags[b]}/{a}")
        print("Dry run: no network access, nothing verified.")
        return 0

    problems: list[str] = []
    apks: dict[str, list[Path]] = {}
    tag_commits: dict[str, str | None] = {}
    if args.from_dir:
        base = Path(args.from_dir)
        for b in cfg["brands"]:
            apks[b] = [base / tags[b] / a for a in assets_for(cfg, b, version)]
            tag_commits[tags[b]] = git_tag_commit(tags[b])
    else:
        out = Path(args.download_dir)
        out.mkdir(parents=True, exist_ok=True)
        for b in cfg["brands"]:
            t = tags[b]
            try:
                rel = json.loads(gh_get(f"https://api.github.com/repos/{repo}/releases/tags/{t}", token))
            except urllib.error.HTTPError as e:
                problems.append(f"{t}: no published release ({e.code})")
                apks[b] = []
                continue
            if rel.get("draft") or rel.get("prerelease"):
                problems.append(f"{t}: release is a draft or prerelease, the updater ignores it")
            try:
                ref = json.loads(gh_get(f"https://api.github.com/repos/{repo}/git/ref/tags/{t}", token))
                obj = ref["object"]
                while obj["type"] == "tag":  # annotated tag -> commit
                    obj = json.loads(gh_get(obj["url"], token))["object"]
                tag_commits[t] = obj["sha"]
            except (urllib.error.HTTPError, KeyError, ValueError) as e:
                problems.append(f"{t}: cannot resolve the tag commit ({e})")
                tag_commits[t] = None
            by_name = {a["name"]: a for a in rel.get("assets", [])}
            apks[b] = []
            (out / t).mkdir(exist_ok=True)
            for name in assets_for(cfg, b, version):
                asset = by_name.get(name)
                if not asset:
                    problems.append(f"{t}: asset {name} missing from the release")
                    continue
                dest = out / t / name
                dest.write_bytes(gh_get(asset["url"], token, accept="application/octet-stream"))
                digest = asset.get("digest")
                if digest and digest != "sha256:" + sha256_file(dest):
                    problems.append(f"{t}: {name} does not match its published digest {digest}")
                apks[b].append(dest)
                print(f"  downloaded {t}/{name}")

    known = {t: c for t, c in tag_commits.items() if c}
    commit = args.expected_commit
    if known:
        tp, _ = check_tag_set(tag_commits, commit, allow_absent=False)
        problems += tp
        if not commit and len(set(known.values())) == 1:
            commit = next(iter(known.values()))
    elif args.from_dir:
        print("note: the tags are not in the local git repository, so tag commits were not compared (--from-dir)")
    if commit:
        print(f"Expected source commit: {commit}")

    # Bare and versioned ARM asset of a brand are copies of one file.
    for b in cfg["brands"]:
        files = [p for p in apks.get(b, []) if p.is_file()]
        bare, versioned = (Path(f"{cfg['identity'][b]['assetPrefix']}.apk"), Path(f"{cfg['identity'][b]['assetPrefix']}-v{version}.apk"))
        pair = [p for p in files if p.name in (bare.name, versioned.name)]
        if len(pair) == 2 and sha256_file(pair[0]) != sha256_file(pair[1]):
            problems.append(f"{tags[b]}: {bare.name} and {versioned.name} differ (they must be the same build)")

    report: list = []
    bt = find_build_tools(args.build_tools)
    problems += verify_set(apks, cfg, bt, "release", version, version_code, commit,
                           args.legacy_no_build_info, report)
    return finish(problems, report, args.json_report, f"post-release verification of {version}")


def finish(problems: list[str], report: list, json_report: str | None, what: str) -> int:
    if json_report:
        Path(json_report).write_text(json.dumps({"ok": not problems, "problems": problems, "apks": report}, indent=2),
                                     encoding="utf-8")
    if problems:
        print(f"\nFAILED: {what}")
        for p in problems:
            print(f"  - {p}")
        return 1
    print(f"\nOK: {what}")
    return 0


# ---------------------------------------------------------------------------------------------- selftest

def selftest(cfg: dict) -> int:
    problems = []
    rc_script = (ROOT / ".github" / "scripts" / "verify-rc-apk.sh").read_text(encoding="utf-8")
    for b in cfg["brands"]:
        i = cfg["identity"][b]
        m = re.search(rf'^\s*{b}\)\s+PKG="([^"]+)";\s+CERT="([0-9a-f]+)"', rc_script, re.M)
        if not m:
            problems.append(f"verify-rc-apk.sh has no entry for {b}")
        elif (m.group(1), m.group(2)) != (i["package"], i["certSha256"]):
            problems.append(f"verify-rc-apk.sh {b} package/pin differ from brand-release.json")
    gradle = (ROOT / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    for b in cfg["brands"]:
        i = cfg["identity"][b]
        # The flavor block is the create("<brand>") block that sets applicationId (signingConfigs has one too).
        blocks = [m.group(1) for m in re.finditer(rf'create\("{b}"\)\s*\{{(.*?)\n\s*\}}', gradle, re.S)]
        body = next((x for x in blocks if "applicationId" in x), None)
        if body is None:
            problems.append(f"build.gradle.kts has no {b} flavor")
            continue
        for label, pattern, want in (
            ("applicationId", r'applicationId = "([^"]+)"', i["package"]),
            ("RELEASE_TAG_PREFIX", r'"RELEASE_TAG_PREFIX", "\\"([^"\\]*)\\""', i["tagPrefix"]),
            ("UPDATE_APK_PREFIX", r'"UPDATE_APK_PREFIX", "\\"([^"\\]*)\\""', i["assetPrefix"]),
            ("REPO_PATH", r'"REPO_PATH", "\\"([^"\\]*)\\""', cfg["repo"]),
        ):
            m = re.search(pattern, body)
            if not m or m.group(1) != want:
                problems.append(f"build.gradle.kts {b} {label} is {m.group(1) if m else 'missing'}, brand-release.json says {want}")
    if "owntv-build-info.json" not in gradle:
        problems.append("build.gradle.kts does not generate assets/owntv-build-info.json")
    # Parser self-checks.
    try:
        v, t = parse_release_tags(cfg, "v1.2.3,allaccess-v1.2.3,5star-v1.2.3,supreme-v1.2.3")
        assert v == "1.2.3" and t["goat"] == "v1.2.3" and t["allaccess"] == "allaccess-v1.2.3"
        for bad in ("v1.2.3,allaccess-v1.2.3,5star-v1.2.3", "v1.2.3,allaccess-v1.2.4,5star-v1.2.3,supreme-v1.2.3"):
            try:
                parse_release_tags(cfg, bad)
                problems.append(f"tag parser accepted {bad}")
            except UsageError:
                pass
        p, s = check_tag_set({"a": "1" * 40, "b": None}, None, True)
        assert s == "invalid" and p
        p, s = check_tag_set({"a": "1" * 40, "b": "2" * 40}, None, True)
        assert s == "invalid" and p
        p, s = check_tag_set({"a": None, "b": None}, None, True)
        assert s == "absent" and not p
        p, s = check_tag_set({"a": "1" * 40, "b": "1" * 40}, "1" * 40, True)
        assert s == "complete" and not p
        assert version_code_for("4.6.3") == 40603
    except AssertionError as e:
        problems.append(f"internal self-check failed: {e!r}")
    return finish(problems, [], None, "brand-release selftest")


# ---------------------------------------------------------------------------------------------- CLI

def parse_apk_args(values: list[str], cfg: dict) -> dict[str, list[Path]]:
    out: dict[str, list[Path]] = {}
    for v in values or []:
        if "=" not in v:
            raise UsageError(f"--apk takes brand=path (got {v})")
        b, path = v.split("=", 1)
        if b not in cfg["brands"]:
            raise UsageError(f"unknown brand '{b}' in --apk")
        out.setdefault(b, []).append(Path(path))
    return out


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--config", default=str(CONFIG_PATH), help="brand-release.json (default: %(default)s)")
    sub = ap.add_subparsers(dest="cmd", required=True)

    sub.add_parser("selftest", help="check the release configuration against the build and RC scripts")

    vs = sub.add_parser("verify-set", help="verify one APK set covering all four brands")
    vs.add_argument("--apk", action="append", required=True, metavar="BRAND=PATH", help="repeat; at least one per brand")
    vs.add_argument("--mode", choices=["release", "debug"], default="release")
    vs.add_argument("--version-name")
    vs.add_argument("--version-code")
    vs.add_argument("--commit", help="expected source commit (full SHA)")
    vs.add_argument("--allow-missing-build-info", action="store_true",
                    help="accept APKs without assets/owntv-build-info.json (APKs built before BP3); the commit is then unverified")
    vs.add_argument("--build-tools", help="Android build-tools directory (default: $BT, $ANDROID_HOME, local.properties)")
    vs.add_argument("--json-report")

    vb = sub.add_parser("verify-brand", help="per-APK checks for one brand (no cross-brand comparison)")
    vb.add_argument("--brand", required=True)
    vb.add_argument("--mode", choices=["release", "debug"], default="release")
    vb.add_argument("--version-name")
    vb.add_argument("--version-code")
    vb.add_argument("--commit", help="expected source commit (full SHA)")
    vb.add_argument("--allow-missing-build-info", action="store_true")
    vb.add_argument("--build-tools")
    vb.add_argument("apks", nargs="+")

    ct = sub.add_parser("check-tags", help="the four tags of a version are all absent or all on one commit (local git)")
    ct.add_argument("--version-name", required=True)
    ct.add_argument("--commit", help="the commit the tags must point to")
    ct.add_argument("--require-present", action="store_true", help="fail if the tags do not exist yet")

    pl = sub.add_parser("plan", help="print tag, release and asset names for a version as JSON")
    pl.add_argument("--version-name", required=True)

    pr = sub.add_parser("post-release", help="verify the four PUBLISHED releases of a version, by explicit tags")
    pr.add_argument("--tags", required=True, help="comma-separated, one per brand, e.g. v4.6.3,allaccess-v4.6.3,5star-v4.6.3,supreme-v4.6.3")
    pr.add_argument("--repo", help="owner/name (default: brand-release.json repo)")
    pr.add_argument("--expected-commit", help="the commit the release must have been built from")
    pr.add_argument("--download-dir", default="release-check", help="where downloaded assets go (default: %(default)s)")
    pr.add_argument("--from-dir", help="verify assets already on disk as <dir>/<tag>/<asset> instead of downloading")
    pr.add_argument("--dry-run", action="store_true", help="print what would be fetched; no network, no verification")
    pr.add_argument("--legacy-no-build-info", action="store_true",
                    help="accept releases built before BP3 (no build-info asset); the commit is then checked through the tags only")
    pr.add_argument("--build-tools")
    pr.add_argument("--json-report")

    args = ap.parse_args(argv)
    try:
        cfg = load_config(Path(args.config))
        if args.cmd == "selftest":
            return selftest(cfg)
        if args.cmd == "plan":
            version_code_for(args.version_name)
            print(json.dumps({
                "versionName": args.version_name,
                "versionCode": version_code_for(args.version_name),
                "latestBrand": cfg["latestBrand"],
                "brands": {b: {"tag": tags_for(cfg, args.version_name)[b],
                               "releaseName": f"{cfg['identity'][b]['releaseName']} v{args.version_name}",
                               "assetPrefix": cfg["identity"][b]["assetPrefix"],
                               "package": cfg["identity"][b]["package"],
                               "assets": assets_for(cfg, b, args.version_name)} for b in cfg["brands"]},
            }, indent=2))
            return 0
        if args.cmd == "check-tags":
            version_code_for(args.version_name)
            if args.commit and not SHA_RE.match(args.commit):
                raise UsageError("--commit must be a full 40-character lowercase SHA")
            tc = {t: git_tag_commit(t) for t in tags_for(cfg, args.version_name).values()}
            for t, c in tc.items():
                print(f"  {t}: {c or 'absent'}")
            problems, state = check_tag_set(tc, args.commit, allow_absent=not args.require_present)
            print(f"tag set state: {state}")
            return finish(problems, [], None, f"tag set for {args.version_name}")
        if args.cmd == "verify-set":
            name, code = check_version_pair(args.version_name, args.version_code)
            if args.mode == "release" and name is None:
                raise UsageError("release mode needs --version-name and --version-code")
            if args.commit and not SHA_RE.match(args.commit):
                raise UsageError("--commit must be a full 40-character lowercase SHA")
            if args.mode == "release" and not args.commit and not args.allow_missing_build_info:
                raise UsageError("release mode needs --commit (or --allow-missing-build-info for pre-BP3 APKs)")
            apks = parse_apk_args(args.apk, cfg)
            bt = find_build_tools(args.build_tools)
            report: list = []
            problems = verify_set(apks, cfg, bt, args.mode, name, code, args.commit, args.allow_missing_build_info, report)
            label = "four-brand release set" if args.mode == "release" else "four-brand DEBUG set (never valid for release)"
            return finish(problems, report, args.json_report, label)
        if args.cmd == "verify-brand":
            name, code = check_version_pair(args.version_name, args.version_code)
            if args.brand not in cfg["brands"]:
                raise UsageError(f"unknown brand '{args.brand}'")
            if args.mode == "release" and (name is None or (not args.commit and not args.allow_missing_build_info)):
                raise UsageError("release mode needs --version-name, --version-code and --commit")
            if args.commit and not SHA_RE.match(args.commit):
                raise UsageError("--commit must be a full 40-character lowercase SHA")
            bt = find_build_tools(args.build_tools)
            problems, report = [], []
            for apk in map(Path, args.apks):
                if not apk.is_file():
                    problems.append(f"{apk} does not exist")
                    continue
                info = inspect_apk(apk, bt)
                errs = check_apk(info, args.brand, cfg["identity"][args.brand], args.mode, name, code, args.commit,
                                 args.allow_missing_build_info)
                print(f"[{'PASS' if not errs else 'FAIL'}] {args.brand} {apk.name}: {info.get('package')} {info.get('versionName')} ({info.get('versionCode')})")
                problems += [f"{apk.name}: {e}" for e in errs]
            return finish(problems, report, None, f"{args.brand} APK check ({args.mode})")
        if args.cmd == "post-release":
            return post_release(args, cfg)
    except UsageError as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    return 2


if __name__ == "__main__":
    sys.exit(main())
