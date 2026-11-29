# Nuvio Family

A small family fork of [NuvioTV](https://github.com/NuvioMedia/NuvioTV). It is upstream's latest
**stable** release plus one feature: **Continue Watching prefetch**. When a Continue Watching or Next Up
card stays focused for half a second, the app starts the same add-on stream search the stream screen
would run, so pressing the card opens on results that are already loading or loaded.

The fork only exists until upstream ships this itself
([NuvioMedia/NuvioTV#2290](https://github.com/NuvioMedia/NuvioTV/issues/2290)). After that it goes away
and the TVs go back to the official app. For anything else (features, bugs, docs, the project's own
README) see upstream; please don't file issues here.

## What differs from upstream

The `family` branch is an upstream release tag plus a few commits:

1. Prefetch Continue Watching sources on focus (written so it can go upstream as-is).
2. The in-app updater reads this repository's releases instead of upstream's.
3. The version scheme below.
4. `.github/workflows/family-release.yml` (build and publish) and `family/` (daily upstream sync,
   badged icons and the "Nuvio Family" label).

Upstream files are otherwise untouched. The release build copies `family/res*` over the app's resources
right before Gradle runs, so the installed app is called **Nuvio Family** and its launcher icon and TV
banner have a small amber "family" badge. The side-by-side benchmark build is called **Nuvio Test**.

## Releases and updates

- A daily job checks upstream's latest stable release. When there is a new one, it rebases the family
  commits onto that tag, then runs the **Family release** workflow on GitHub Actions. The workflow
  builds the same APK set upstream ships (`app-full-{armeabi-v7a,arm64-v8a,x86,x86_64,universal}-release.apk`),
  signs it with the family key and publishes a GitHub release.
- The app's own updater (Settings > About > Check for updates, or automatic) finds those releases and
  installs the APK for the device's ABI. Releases are signed with a different key than upstream's, so
  switching between the official app and this fork means uninstalling one first.

## Version scheme

`<upstream version>+family.<n>`, for example `1.1.1+family.3`; versionCode is
`<upstream versionCode> * 100 + n`. Updates are ordered like this:

```
1.1.1  <  1.1.1+family.1  <  1.1.1+family.2  <  1.1.2  <  1.1.2+family.1
```

So a family build is always newer than the upstream release it is based on, and a new upstream
release beats every family build of the previous one.

## License

GPL-3.0, like upstream; see [LICENSE](../LICENSE). All credit for the app goes to the
[NuvioTV contributors](https://github.com/NuvioMedia/NuvioTV/graphs/contributors).
