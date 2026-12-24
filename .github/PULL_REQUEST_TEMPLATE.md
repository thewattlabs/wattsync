## Summary

<!-- What the change does and why. Link the issue it fixes: "Fixes #123". -->

## Testing

<!-- The commands you ran, and any manual check (two pairs, a vault, a real remote). -->

- [ ] `cargo test --manifest-path crypto-core/Cargo.toml --all-features`
- [ ] `cargo fmt --manifest-path crypto-core/Cargo.toml --check`
- [ ] `cargo clippy --manifest-path crypto-core/Cargo.toml --all-targets --all-features -- -D warnings`
- [ ] `cargo deny --manifest-path crypto-core/Cargo.toml check advisories bans licenses sources`
- [ ] `./gradlew :core:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug`

## Checklist

- [ ] Safety, deletion, crypto and wire-format changes come with a regression test that fails without the fix
- [ ] `crypto-core` behaviour still matches the Cryptomator vault format 8 / filen v3 specification, or the vector
      under `crypto-core/tests/vectors/` was updated deliberately
- [ ] No credentials, host keys, tokens or vault masterkeys in code, tests or fixtures
- [ ] Dependencies that need a newer AGP or `compileSdk` are a deliberate migration, with the pins, Dependabot
      ignores and CI updated together
- [ ] The change is licensed under the project's [AGPL-3.0 License](../LICENSE)
- [ ] The documents that describe this behaviour are updated: [README](../README.md), [SPECS](../SPECS.md),
      [DESIGN](../DESIGN.md), [CONTRIBUTING](../CONTRIBUTING.md) or [AGENTS](../AGENTS.md)
- [ ] A landed slice of [DESIGN](../DESIGN.md) moves its row in that document's adoption table
