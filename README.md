# wattsync

Privacy-friendly folder and file synchronisation, cloud and local drives, Cryptomator compatible.

Multiplatform app (Android now, desktop and web later) for two-way sync and one-way backup between local storage, WebDAV, filen.io and SFTP, with optional Cryptomator vault encryption.

See [docs/plan.md](docs/plan.md) for the architecture, decisions and delivery phases.

## Repository layout

- `crypto-core/` — Rust crate with the Cryptomator vault crypto primitives (JNI bindings for Android/JVM, Wasm bindings for Web)
- `core/` — Kotlin Multiplatform shared module (sync pair model, backend SPI, transfer log)
- `androidApp/` — Android app
