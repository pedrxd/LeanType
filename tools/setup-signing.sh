#!/usr/bin/env bash
# Generates the Android release keystore and uploads the four signing secrets
# the release workflow needs. Nothing sensitive is printed or left on disk
# beyond the keystore itself.
#
# Usage: tools/setup-signing.sh [owner/repo]
set -euo pipefail

REPO="${1:-pedrxd/LeanType}"
KEYSTORE="leantype-release.jks"
ALIAS="leantype"
VALIDITY=10000
DNAME="CN=LeanType, O=LeanBitLab, C=ES"

die() {
    echo "error: $*" >&2
    exit 1
}

command -v keytool >/dev/null 2>&1 || die "keytool not found, install a JDK 17 or newer"
command -v gh >/dev/null 2>&1 || die "gh not found, install the GitHub CLI"

gh auth status >/dev/null 2>&1 || die "gh is not authenticated, run 'gh auth login'"

# base64 must not wrap the output, or the workflow cannot decode it back
if base64 --version >/dev/null 2>&1; then
    B64=(base64 -w0)
else
    B64=(base64)
fi

read -r -s -p "Keystore password (used for both store and key): " STORE_PASS
echo
read -r -s -p "Repeat password: " STORE_PASS_CONFIRM
echo
[ -n "$STORE_PASS" ] || die "empty password"
[ "$STORE_PASS" = "$STORE_PASS_CONFIRM" ] || die "passwords do not match"

export STORE_PASS

if [ -f "$KEYSTORE" ]; then
    echo "Keystore $KEYSTORE already exists, reusing it instead of replacing it."
    keytool -list -keystore "$KEYSTORE" -storepass:env STORE_PASS >/dev/null 2>&1 \
        || die "the password does not open $KEYSTORE"
else
    echo "Generating $KEYSTORE"
    keytool -genkeypair \
        -keystore "$KEYSTORE" \
        -alias "$ALIAS" \
        -keyalg RSA \
        -keysize 4096 \
        -validity "$VALIDITY" \
        -dname "$DNAME" \
        -storepass:env STORE_PASS \
        -keypass:env STORE_PASS
fi

echo "Uploading secrets to $REPO"
"${B64[@]}" "$KEYSTORE" | gh secret set RELEASE_KEYSTORE --repo "$REPO"
gh secret set RELEASE_KEY_ALIAS --repo "$REPO" --body "$ALIAS"
printf '%s' "$STORE_PASS" | gh secret set RELEASE_STORE_PASSWORD --repo "$REPO"
printf '%s' "$STORE_PASS" | gh secret set RELEASE_KEY_PASSWORD --repo "$REPO"

cat <<EOF

Done. Secrets uploaded to $REPO.

Back up $KEYSTORE and its password somewhere safe before the next release.
An Android signing key cannot be rotated: if it is lost, installed copies of
the app can never be updated again and users have to reinstall from scratch.
GitHub secrets are not a backup, they can only be overwritten, not read back.

The keystore is already ignored by .gitignore, keep it out of git.
EOF
