# Third-party notices

DriveSync source is under the [MIT License](LICENSE). Dependencies retain their upstream terms.

## Windows filesystem

WinFsp - Windows File System Proxy, Copyright (C) Bill Zissimopoulos  
[WinFsp source repository](https://github.com/winfsp/winfsp) · [WinFsp 2.1 license and FLOSS exception](https://github.com/winfsp/winfsp/blob/v2.1/License.txt)

DriveSync Windows uses the WinFsp runtime installed independently by the user. The DriveSync installer links to the official driver downloads and does not include the driver MSI.

The Windows build also uses `winfsp` **0.13.3+winfsp-2.1** and `winfsp-sys` **0.12.2+winfsp-2.1**. Both use **LGPL-3.0-only** and come from the [matching upstream source revision](https://github.com/SnowflakePowered/winfsp-rs/tree/8356f197ddc6df7cdca8a6c3002c23a221c559b3). The crate archives are available from the registry as [winfsp](https://static.crates.io/crates/winfsp/winfsp-0.13.3%2Bwinfsp-2.1.crate) and [winfsp-sys](https://static.crates.io/crates/winfsp-sys/winfsp-sys-0.12.2%2Bwinfsp-2.1.crate). The [LGPLv3](licenses/winfsp-rs-LGPL-3.0.md) and [GPLv3](licenses/winfsp-rs-GPL-3.0.md) texts are included.

To rebuild DriveSync with changed bindings, check out DriveSync at the matching release tag and extract the two matching crate archives to local directories. Add a `[patch.crates-io]` section to `desktop/src-tauri/Cargo.toml` that sets `winfsp = { path = "path/to/winfsp" }` and `winfsp-sys = { path = "path/to/winfsp-sys" }`. Regenerate the lockfile entries for those two crates with `cargo update -p winfsp -p winfsp-sys` and run the Windows build described in the [release guide](docs/RELEASE.md). DriveSync places no restriction on modification or reverse engineering for debugging modifications of these LGPL components.

## Other dependencies

The Android app includes AndroidX and Kotlin libraries under [Apache 2.0](licenses/Apache-2.0.txt), and the Bouncy Castle Java provider, PKIX, and utility libraries at **1.79** under the [Bouncy Castle license](licenses/Bouncy-Castle-1.79.html).

The exact Rust dependency versions and checksums are recorded in [Cargo.lock](desktop/src-tauri/Cargo.lock). Frontend packages are pinned in [package-lock.json](desktop/package-lock.json). Android dependencies start with the [Gradle version catalog](android/gradle/libs.versions.toml) and the [application build file](android/app/build.gradle.kts). Keep the license and copyright notices supplied with the packages when redistributing them.
