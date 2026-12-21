# Build and release

## Toolchain

Use Temurin 21.0.12+8 and the Android SDK. Set `JAVA_HOME` and `ANDROID_HOME` for your installation. Use the SDK command-line tools to install platform 37.0 and build tools 36.0.0. The app targets API 37, supports API 31 and newer, and compiles to JVM 17 bytecode.

```sh
sdkmanager 'platforms;android-37.0' 'build-tools;36.0.0' 'platform-tools'
export PATH="$ANDROID_HOME/build-tools/36.0.0:$ANDROID_HOME/platform-tools:$PATH"
echo '55243ef57851f12b070ad14f7f5bb8302daceeebc5bce5ece5fa6edb23e1145c  gradle/wrapper/gradle-wrapper.jar' | sha256sum --check -
./gradlew --no-daemon --console=plain :app:lintDebug :app:testDebugUnitTest \
  :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease
```

The Gradle wrapper pins version 9.4.1 and checks the distribution digest. The project pins Android Gradle Plugin 9.2.1 and Kotlin and Compose compiler plugins 2.2.21. Without release credentials, these commands produce an installable debug build and an unsigned release build. See [testing](testing.md) for the separate emulator checks.

The [v0.2.1 build](../releases/v0.2.1.md) uses version code 9 and the name `0.2.1`. It updates the signed v0.2.0 package in place. Install the debug APK as `dev.nostos.debug` for testing. It has its own history and credentials. The published app uses `dev.nostos`. An unsigned APK cannot be installed as an update.

## Signing and verification

The distribution package is `dev.nostos`. Android updates require the existing signing identity and a higher version code. The private PKCS12 file and its passphrase belong outside the checkout. Keep protected backups of both. They are never uploaded to GitHub. Starting with v0.2.0, the public signing certificate SHA-256 digest is `9e6ecb78d12b3e42f8ef3a0a28f9506d6dfb9e84bcd148bc1901aee87341304b`.

The signing key for v0.1.0 through v0.1.4 was unavailable when v0.2.0 shipped. Those versions use `5ee036fa2a07d832f97e230a45486206f27c0d5315c77af1a5ae5f85852138c1`. The verifier pins each release to its own signer. Android will reject installation over a version signed by the earlier key. Export chats before uninstalling an earlier version. Uninstalling erases its app data. Keep the v0.2.0 signing key for every future update.

Set `NOSTOS_KEYSTORE` to the absolute path of the existing store, alias `nostos`. Supply `NOSTOS_STORE_PASSWORD` from a local secret manager for the build process. Both the key and store use that password. Avoid shell tracing, log capture of environment variables and inline secrets.

Choose the approved new release version and set `TAG` in the shell to its full tag including the leading `v`. Change the app version name to match it without that prefix, check the code against all published versions and add the mapping to `tools/verify_apk.py`. Version v0.2.0 uses code 8 after v0.1.4 used code 7. Never reuse a published version or tag.

Build from a clean checkout to avoid incremental compiler differences. Keep the mapping file privately for debugging.

```sh
set -eu
test -n "$TAG"
apk="Nostos-$TAG.apk"
test ! -e "releases/$TAG.sha256"
./gradlew --no-daemon :app:clean :app:assembleRelease
unset NOSTOS_KEYSTORE NOSTOS_STORE_PASSWORD
mkdir -p dist
cp app/build/outputs/apk/release/app-release.apk "dist/$apk"
apksigner verify --verbose --print-certs "dist/$apk"
(cd dist && sha256sum "$apk" > "$apk.sha256")
cp "dist/$apk.sha256" "releases/$TAG.sha256"
python3 tools/verify_apk.py "$TAG"
```

The [verifier](../tools/verify_apk.py) compares the APK with the checked-in digest and its sidecar, checks the signing certificate and APK signature, package, version, permission list, assistant intent, backup flags and archive contents. A different digest requires investigation. Never replace a published digest to accommodate a different local build.

## Publishing a tested artifact

Prepare matching notes in `releases/$TAG.md`. Check in the release notes and the digest from the signed artifact. Run the protocol, UI and [installation tests](testing.md) on that build. Keep test inputs, keys, local addresses and real replies out of the checkout.

Before each push, check the complete outbound history including author and tag metadata, plus an export of every tracked file. Inspect the APK, unpacked resources, binary strings, notes and both assets. Run a secret scanner and a private identifying-data scan. Review screenshots visually for synthetic content and strip metadata. Keep scan reports outside the repository.

The [Android workflow](../.github/workflows/android.yml) runs checks on main, `codex/**` branches, pull requests to main, manual runs and matching version tags. Both the build and disposable emulator jobs have read-only repository access. Push the reviewed main commit and check the results before pushing a version tag. Prepare the draft from that precise commit. On a public repository, publishing makes the APK and checksum available to everyone.

```sh
gh release create "$TAG" --draft --target "$(git rev-parse HEAD)" \
  --title "Nostos $TAG" --notes-file "releases/$TAG.md" \
  "dist/$apk" "dist/$apk.sha256"
export GITHUB_REPOSITORY="$(gh repo view --json nameWithOwner --jq .nameWithOwner)"
python3 tools/publish.py "$TAG"
git tag -a "$TAG" -m "Nostos $TAG"
```

After checking the annotated tag and repeating the privacy scan, push only the intended tag.

```sh
git push origin "refs/tags/$TAG"
```

The tag job runs after the checks. It uses the scoped workflow token to validate the repository visibility, draft, tag target, title, notes and both assets. It downloads and verifies the signed APK, rechecks the draft, destination, visibility and remote tag and promotes those same uploads. Missing or mismatched inputs stop publication. The signing key stays off the runner. After publication, download the release into a new directory and run `python3 tools/verify_apk.py "$TAG" DIRECTORY` on the downloaded files.
