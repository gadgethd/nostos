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

## Signing and verification

The distribution package is `dev.nostos`. Android updates require the existing signing identity and a higher version code. The private PKCS12 file and its passphrase belong outside the checkout. Keep protected backups of both. They are never uploaded to GitHub. The public signing certificate SHA-256 digest is `5ee036fa2a07d832f97e230a45486206f27c0d5315c77af1a5ae5f85852138c1`.

Set `NOSTOS_KEYSTORE` to the absolute path of the existing store, alias `nostos`. Supply `NOSTOS_STORE_PASSWORD` from a local secret manager for the build process. Both the key and store use that password. Avoid shell tracing, log capture of environment variables and inline secrets.

Build from a clean checkout to avoid incremental compiler differences. Keep the mapping file privately for debugging. Version code 3 belonged to the local preview. The v0.1.2 release uses code 4 so Android can upgrade either the preview or v0.1.1 in place.

```sh
./gradlew --no-daemon :app:clean :app:assembleRelease
unset NOSTOS_KEYSTORE NOSTOS_STORE_PASSWORD
mkdir -p dist
cp app/build/outputs/apk/release/app-release.apk dist/Nostos-v0.1.2.apk
(cd dist && sha256sum Nostos-v0.1.2.apk > Nostos-v0.1.2.apk.sha256)
python3 tools/verify_apk.py v0.1.2
```

The [verifier](../tools/verify_apk.py) compares the APK with the checked-in digest and its sidecar, checks the signing certificate and APK signature, package, version, permission list, assistant intent, backup flags and archive contents. A different digest requires investigation. Never replace a published digest to accommodate a different local build.

## Publishing a tested artifact

For a new version, update the version name and code and prepare matching release notes and a SHA-256 file under `releases/`. Record the digest from the actual signed artifact. Run the protocol, UI and [installation tests](testing.md) on that build. Keep test inputs, keys, local addresses and real replies out of the checkout.

Before each push, check the complete outbound history including author and tag metadata, plus an export of every tracked file. Inspect the APK, unpacked resources, binary strings, notes and both assets. Run a secret scanner and a private identifying-data scan. Review screenshots visually for synthetic content and strip metadata. Keep scan reports outside the repository.

The [Android workflow](../.github/workflows/android.yml) runs checks on main, pull requests, manual runs and matching version tags. The check job only has read access. Push the reviewed main commit and check the results before pushing a version tag. Prepare the draft from that precise commit. On a public repository, publishing makes the APK and checksum available to everyone. The example assumes v0.1.2 has not been published yet.

```sh
gh release create v0.1.2 --draft --target "$(git rev-parse HEAD)" \
  --title "Nostos v0.1.2" --notes-file releases/v0.1.2.md \
  dist/Nostos-v0.1.2.apk dist/Nostos-v0.1.2.apk.sha256
export GITHUB_REPOSITORY="$(gh repo view --json nameWithOwner --jq .nameWithOwner)"
python3 tools/publish.py v0.1.2
git tag -a v0.1.2 -m 'Nostos v0.1.2'
```

After checking the annotated tag and repeating the privacy scan, push only the intended tag.

```sh
git push origin refs/tags/v0.1.2
```

The tag job runs after the checks. It uses the scoped workflow token to validate the repository visibility, draft, tag target, title, notes and both assets. It downloads and verifies the signed APK, rechecks the draft, destination, visibility and remote tag and promotes those same uploads. Missing or mismatched inputs stop publication. The signing key stays off the runner. After publication, download the release into a new directory and run `python3 tools/verify_apk.py v0.1.2 DIRECTORY` on the downloaded files.
