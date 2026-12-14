#!/usr/bin/env bash
# Encrypted CI artifacts for production-signed APKs (release-four-brands.yml).
#
# The repository is public: any signed-in GitHub user can download a run's artifacts. Production-signed APKs
# therefore never leave a job unencrypted. Each job SEALS its directory into one OpenPGP file (AES-256, integrity
# protected; gpg refuses a modified file) and uploads only that file; the next job OPENS it, and the SHA-256 of
# every file is checked again after decryption.
#
#   artifact_crypt.sh seal <dir> <out.tar.gpg>   tar the directory (with a SHA-256 manifest) and encrypt it
#   artifact_crypt.sh open <in.tar.gpg> <dir>    decrypt, extract into <dir>, verify every SHA-256
#   artifact_crypt.sh selftest                   seal/open round trip; a tampered file and a wrong passphrase
#                                                must both be refused
#
# The passphrase comes ONLY from the environment variable RELEASE_ARTIFACT_PASSPHRASE (a repository secret in CI).
# It is handed to gpg on a file descriptor, never on the command line, never echoed, and gpg runs with a private
# throw-away GNUPGHOME and no passphrase cache. A missing or short passphrase fails the job.
# Locally (Git Bash, gpg 2.x): export RELEASE_ARTIFACT_PASSPHRASE from a secure store, then `open`.
set -euo pipefail

MANIFEST=".artifact-sha256"
MIN_LEN=32

die() { echo "::error::$*" >&2; exit 1; }

need_pass() {
  [ -n "${RELEASE_ARTIFACT_PASSPHRASE:-}" ] || die "RELEASE_ARTIFACT_PASSPHRASE is missing: create the repository secret before running a release build"
  [ "${#RELEASE_ARTIFACT_PASSPHRASE}" -ge "$MIN_LEN" ] || die "RELEASE_ARTIFACT_PASSPHRASE is shorter than $MIN_LEN characters"
  command -v gpg >/dev/null || die "gpg not found"
}

# Runs gpg in an isolated home, passphrase on fd 3 (never argv, never a file on disk we create).
gpg_sym() {
  local home
  home=$(mktemp -d)
  chmod 700 "$home"
  local rc=0
  GNUPGHOME="$home" gpg --batch --yes --quiet --no-tty --no-symkey-cache --pinentry-mode loopback \
    --passphrase-fd 3 "$@" 3<<<"$RELEASE_ARTIFACT_PASSPHRASE" || rc=$?
  gpgconf --homedir "$home" --kill all >/dev/null 2>&1 || true
  rm -rf "$home"
  return $rc
}

seal() {
  local src=$1 out=$2
  need_pass
  [ -d "$src" ] || die "seal: $src is not a directory"
  [ -n "$(find "$src" -type f ! -name "$MANIFEST" -print -quit)" ] || die "seal: $src is empty"
  (cd "$src" && find . -type f ! -name "$MANIFEST" -print0 | sort -z | xargs -0 sha256sum > "$MANIFEST")
  mkdir -p "$(dirname "$out")"
  tar -C "$src" -cf - . | gpg_sym --symmetric --cipher-algo AES256 --s2k-mode 3 --s2k-digest-algo SHA512 \
    --s2k-count 65011712 --compress-algo none --output "$out"
  rm -f "$src/$MANIFEST"
  # Round trip before anything is uploaded: the sealed file must open and match.
  local check
  check=$(mktemp -d)
  open_into "$out" "$check" >/dev/null
  rm -rf "$check"
  echo "sealed $(find "$src" -type f | wc -l) file(s) -> $(basename "$out") sha256 $(sha256sum "$out" | cut -c1-16)"
}

open_into() {
  local in=$1 dest=$2
  need_pass
  [ -f "$in" ] || die "open: $in not found"
  mkdir -p "$dest"
  local tmp
  tmp=$(mktemp)
  if ! gpg_sym --decrypt --output "$tmp" "$in" 2>/dev/null; then
    rm -f "$tmp"
    die "open: $(basename "$in") could not be decrypted (wrong passphrase or modified file)"
  fi
  tar -C "$dest" -xf "$tmp"
  rm -f "$tmp"
  [ -f "$dest/$MANIFEST" ] || die "open: $(basename "$in") has no checksum manifest"
  (cd "$dest" && sha256sum --quiet -c "$MANIFEST") || die "open: checksum mismatch after decrypting $(basename "$in")"
  local n
  n=$(wc -l < "$dest/$MANIFEST")
  rm -f "$dest/$MANIFEST"
  echo "opened $(basename "$in"): $n file(s), every SHA-256 verified"
}

selftest() {
  need_pass
  local w
  w=$(mktemp -d)
  mkdir -p "$w/src/sub"
  head -c 1048576 /dev/urandom > "$w/src/a.apk"
  head -c 4096 /dev/urandom > "$w/src/sub/b.apk"
  seal "$w/src" "$w/t.tar.gpg"
  open_into "$w/t.tar.gpg" "$w/out"
  cmp -s "$w/src/a.apk" "$w/out/a.apk" && cmp -s "$w/src/sub/b.apk" "$w/out/sub/b.apk" || die "selftest: round trip differs"
  # The sealed file must not contain the plaintext.
  if grep -qF "$(head -c 64 "$w/src/a.apk" | od -An -tx1 | tr -d ' \n' | head -c 32)" <(od -An -tx1 "$w/t.tar.gpg" | tr -d ' \n'); then
    die "selftest: plaintext visible in the sealed file"
  fi
  # A modified file must be refused.
  cp "$w/t.tar.gpg" "$w/bad.tar.gpg"
  local size off
  size=$(stat -c %s "$w/bad.tar.gpg")
  off=$(( size / 2 ))
  printf '\xff' | dd of="$w/bad.tar.gpg" bs=1 seek="$off" conv=notrunc status=none
  if (open_into "$w/bad.tar.gpg" "$w/bad" >/dev/null 2>&1); then die "selftest: a modified file was accepted"; fi
  # A wrong passphrase must be refused.
  if (RELEASE_ARTIFACT_PASSPHRASE="${RELEASE_ARTIFACT_PASSPHRASE}x" open_into "$w/t.tar.gpg" "$w/wrong" >/dev/null 2>&1); then
    die "selftest: a wrong passphrase was accepted"
  fi
  rm -rf "$w"
  echo "artifact encryption selftest OK (round trip, tamper refused, wrong passphrase refused)"
}

case "${1:-}" in
  seal) [ $# -eq 3 ] || die "usage: seal <dir> <out.tar.gpg>"; seal "$2" "$3" ;;
  open) [ $# -eq 3 ] || die "usage: open <in.tar.gpg> <dir>"; open_into "$2" "$3" ;;
  selftest) selftest ;;
  *) die "usage: artifact_crypt.sh seal|open|selftest" ;;
esac
