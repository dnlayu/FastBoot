# Contributing to FastBoot

Thanks for your interest in contributing to FastBoot!

## License terms

By submitting a pull request to this repository, you agree that your contributions are your original work and may be
licensed under the [PolyForm Shield License 1.0.0](LICENSE).

If you have questions about these terms, open an issue before submitting a pull request.

## Code style

Please follow the repository's [`.editorconfig`](.editorconfig):

- UTF-8, LF line endings, 4 spaces for Java/Kotlin/Python/Gradle, 2 spaces for YAML/JSON.
- Aim to keep lines under 120 characters.
- Include the PolyForm Shield 1.0.0 license header at the top of new source files.
- Prefix every Mixin-injected method and field with `fastboot$` and annotate injected helpers/fields with `@Unique`.
- Keep changes to `fastboot2/src/` compatible with the active Stonecutter node (`1.21.1-neoforge`); see
  [docs/BUILD.md](docs/BUILD.md) for how version-specific conditions work.

## Rules for `prefetch/**`

Code executed on prefetch background threads is strictly constrained and checked in CI (`tools/prefetch/static_check.sh`
and `tools/prefetch/jar_checks.sh`):

- No lambdas, method references, streams, or `invokedynamic` string concatenation.
- No logging, `loadClass`, or initializing `Class.forName` on prefetch threads.
- Keep `fastboot2/src/main/resources/prefetch/closure-*.txt` regenerated whenever `prefetch/**` changes
  ([docs/BUILD.md](docs/BUILD.md)).

## Submitting a pull request

1. Build and test locally (`cd fastboot2 && ./gradlew chiseledBuild`, plus `tools/tests/run.sh` for fade, AT-cache,
   or prefetch changes).
2. Keep pull requests focused and describe what changed and how it was tested.
3. For performance changes, include paired measurements comparing loading-done time (before any startup fade) against a
   no-FastBoot baseline on the same machine.
