# Releasing Calabi for Android

Maintainer guide for building signed Android releases, signing and verifying build provenance, and creating prepared source archives.

## Signed release

Use the existing official signing certificate for an upgrade of the official application. A different key cannot replace an installed official APK. Keep keystores and passwords outside Git. For your own distribution, use your own key and certificate fingerprint (`-CertSha256`); it cannot upgrade an installed official APK, and the official publish preview will reject a different signer.

```powershell
pwsh -NoProfile -File scripts/mobile/build-release-android.ps1 -EdgeCa "C:/certificates/edge-ca.crt" -Keystore "C:/release-keys/android-release.jks" -Gradle "C:/Gradle/gradle-8.11.1/bin/gradle.bat"
python scripts/products/product.py manifest android
```

The release script prompts for the password without echoing it and verifies the pinned certificate fingerprint, application version, production CA in the arm64 library, and API endpoint before staging. Artifacts and checksums live in `dist/release-android`. The version code remains `MAJOR*1000000 + MINOR*1000 + PATCH` (for example, `3.0.0` is `3000000`, higher than `2.7.0` at `2070000`).

Validate an upgrade over the previous signed release, preserving credentials, preferences, and device identity, before publishing. Official APKs remain manually downloadable; this application currently has no automatic APK installer.

## Verify release provenance before publishing

From the prepared public build, sign the product manifest with the established release key (kept outside Git), then preview the release:

```powershell
pwsh -NoProfile -File scripts/dev/build.ps1 go run ./scripts/updatekit sign-file --file dist/release-android/build-manifest.json --privkey "C:/release-keys/update-private.key" > dist/release-android/build-manifest.json.sig
python scripts/products/publish-release.py android
```

The preview verifies the manifest signature, installer hashes, product version, fixed core, and complete installer set. `--publish` additionally requires an existing public tag at the recorded product source commit. Release tags and publication are separate operations. Android APK updates are distributed manually; this release preview does not publish a desktop update descriptor.

## Prepared source archive

From the prepared build, create a source archive for another build machine:

```sh
python scripts/products/product.py archive android --destination ../calabi-android-source.zip --edge-ca "C:/certificates/edge-ca.crt"
```

The archive includes only recorded public source inputs, their provenance, and the optional public CA. It works without a Git checkout and refuses development overrides, changed inputs, or private keys. Use the selected Android product commit and its pinned core on the destination build machine. A source ZIP is not an APK or an application update.
